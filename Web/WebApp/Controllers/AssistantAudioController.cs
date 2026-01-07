using Microsoft.AspNetCore.Mvc;
using Microsoft.Extensions.Logging;
using Services.Services;
using Services.Thingsboard_Services;
using System.Text.Json;
using System.Net.Http.Headers;
using Whisper.net;
using Whisper.net.Ggml;

namespace WebApp.Controllers;

[ApiController]
[Route("api/assistant/audio")]
public class AssistantAudioController : ControllerBase
{
    private readonly IConfiguration _configuration;
    private readonly ILogger<AssistantAudioController> _logger;
    private readonly IDeviceService _deviceService;
    private readonly IThingsboardService _thingsboardService;
    private readonly string _modelPath;

    public AssistantAudioController(
        IConfiguration configuration,
        ILogger<AssistantAudioController> logger,
        IDeviceService deviceService,
        IThingsboardService thingsboardService)
    {
        _configuration = configuration;
        _logger = logger;
        _deviceService = deviceService;
        _thingsboardService = thingsboardService;
        _modelPath = Path.Combine(Directory.GetCurrentDirectory(), "Models", "ggml-base.bin");
    }

    /// <summary>
    /// Nhận luồng âm thanh PCM/WAV từ ESP32 và xử lý qua Gemini
    /// </summary>
    [HttpPost]
    public async Task<IActionResult> ProcessAudio(IFormFile audioFile, [FromQuery] string? userId)
    {
        if (audioFile == null || audioFile.Length == 0)
        {
            return BadRequest(new { error = "No audio data received" });
        }

        try
        {
            _logger.LogInformation("--- NEW AUDIO REQUEST ---");
            _logger.LogInformation("Received audio from ESP32: {FileName}, Size: {Size} bytes", audioFile.FileName, audioFile.Length);

            using var ms = new MemoryStream();
            await audioFile.CopyToAsync(ms);
            byte[] audioBytes = ms.ToArray();

            // 1. Chuyển đổi PCM sang Text cục bộ dùng Whisper
            string transcribedText = await SpeechToTextLocal(audioBytes);
            _logger.LogInformation("Local STT Result: {Text}", transcribedText);

            // 2. Kiểm tra từ khóa Wake Word
            string lowerText = transcribedText.ToLower().Trim();
            _logger.LogInformation("[Assistant] Whisper heard: '{Text}'", lowerText);

            bool hasWakeWord = lowerText.Contains("smarthome") || 
                              lowerText.Contains("smart home") || 
                              lowerText.Contains("smar home") ||
                              lowerText.Contains("mắt h") || 
                              lowerText.Contains("mắt hô") ||
                              lowerText.Contains("mắc h") ||
                              lowerText.Contains("ma t") ||
                              lowerText.Contains("mát h");

            if (!hasWakeWord)
            {
                _logger.LogWarning("Wake word not detected. SKIP. Heard: {Text}", transcribedText);
                return new JsonResult(new { message = "", ttsUrl = "", transcription = transcribedText });
            }

            // 3. Gọi Gemini với DỮ LIỆU TEXT (Cực kỳ tiết kiệm token)
            _logger.LogInformation("Calling Gemini with Text...");
            var result = await HandleGeminiText(transcribedText, userId);
            
            // Ép kiểu result về object để dễ lấy dữ liệu
            string msg = "";
            string? url = "";

            if (result is { } obj)
            {
                msg = obj.GetType().GetProperty("message")?.GetValue(obj)?.ToString() ?? "";
                url = obj.GetType().GetProperty("ttsUrl")?.GetValue(obj)?.ToString() ?? GenerateTtsUrl(msg);
            }

            _logger.LogInformation("Final Response: {Msg}, TTS: {Url}", msg, url);

            return new JsonResult(new { message = msg, ttsUrl = url, transcription = transcribedText });
        }
        catch (Exception ex)
        {
            _logger.LogError(ex, "Error processing ESP32 audio");
            string errorMsg = "Có lỗi hệ thống xảy ra.";
            return StatusCode(500, new { message = errorMsg, ttsUrl = GenerateTtsUrl(errorMsg) });
        }
    }

    private string GenerateTtsUrl(string text)
    {
        if (string.IsNullOrEmpty(text)) return "";
        return $"{Request.Scheme}://{Request.Host}/api/assistant/audio/tts?text={Uri.EscapeDataString(text)}";
    }

    private async Task<string> SpeechToTextLocal(byte[] pcmData)
    {
        try
        {
            if (!System.IO.File.Exists(_modelPath)) return "Error: Model not found";

            using var factory = WhisperFactory.FromPath(_modelPath);
            using var processor = factory.CreateBuilder()
                .WithLanguage("vi")
                .WithPrompt("Xin chào trợ lý SmartHome. Hãy giúp tôi bật đèn, khóa cửa.") // Thêm prompt để Whisper hiểu bối cảnh
                .Build();

            // 1. Tính toán âm lượng (RMS) và khử nhiễu cơ bản
            double sum = 0;
            var floatSamples = new float[pcmData.Length / 2];
            
            // High-pass filter (RC filter đơn giản để loại bỏ rumble < 100Hz)
            float lastIn = 0, lastOut = 0;
            float alpha = 0.95f; // Hệ số lọc

            for (int i = 0; i < floatSamples.Length; i++)
            {
                short sample = BitConverter.ToInt16(pcmData, i * 2);
                float input = sample / 32768f;
                
                // Áp dụng High-pass
                float output = alpha * (lastOut + input - lastIn);
                lastIn = input;
                lastOut = output;
                
                floatSamples[i] = output;
                sum += output * output;
            }
            double rms = Math.Sqrt(sum / floatSamples.Length);
            _logger.LogInformation("[Assistant] Audio Energy (RMS): {RMS:F4}", rms);

            // 2. Chuẩn hóa âm thanh (Normalization)
            float max = 0;
            foreach (var s in floatSamples) if (Math.Abs(s) > max) max = Math.Abs(s);
            
            if (max > 0 && max < 0.6f) {
                float multiplier = 0.6f / max;
                _logger.LogInformation("[Assistant] Normalizing volume x{Mult:F2}", multiplier);
                for (int i = 0; i < floatSamples.Length; i++) floatSamples[i] *= multiplier;
            }

            // 3. Chuyển ngược lại PCM và lưu file debug để người dùng nghe thử
            byte[] processedPcm = new byte[pcmData.Length];
            for (int i = 0; i < floatSamples.Length; i++) {
                short s = (short)Math.Clamp(floatSamples[i] * 32767, -32768, 32767);
                processedPcm[i * 2] = (byte)(s & 0xff);
                processedPcm[i * 2 + 1] = (byte)((s >> 8) & 0xff);
            }

            try {
                string debugPath = Path.Combine(Directory.GetCurrentDirectory(), "wwwroot", "debug_audio.wav");
                System.IO.File.WriteAllBytes(debugPath, AddWavHeader(processedPcm, 16000, 16, 1));
                _logger.LogInformation("[Assistant] Saved debug audio to wwwroot/debug_audio.wav");
            } catch (Exception ex) { _logger.LogWarning("Could not save debug audio: {Msg}", ex.Message); }

            byte[] wavData = AddWavHeader(processedPcm, 16000, 16, 1);
            
            var resultText = "";
            await foreach (var result in processor.ProcessAsync(new MemoryStream(wavData)))
            {
                // Loại bỏ các đoạn text nằm trong ngoặc (thường là ảo giác của Whisper Tiny)
                string text = result.Text.Trim();
                if (text.StartsWith("(") && text.EndsWith(")")) continue;
                resultText += text + " ";
            }

            return resultText.Trim();
        }
        catch (Exception ex)
        {
            _logger.LogError(ex, "Whisper Error");
            return "";
        }
    }

    private async Task<object> HandleGeminiText(string text, string? userId)
    {
        var apiKey = _configuration["GeminiApiKey"];
        if (string.IsNullOrEmpty(apiKey)) return new { message = "API Key error" };

        using var httpClient = new HttpClient();
        httpClient.Timeout = TimeSpan.FromSeconds(30);
        var url = $"https://generativelanguage.googleapis.com/v1beta/models/gemini-2.0-flash:generateContent?key={apiKey}";

        // Define tools for device control (như cũ)
        var tools = new object[]
        {
            new
            {
                function_declarations = new object[]
                {
                    new
                    {
                        name = "control_device",
                        description = "Điều khiển thiết bị bật/tắt hoặc đóng/mở (Đèn, Khóa cửa, Quạt).",
                        parameters = new
                        {
                            type = "object",
                            properties = new
                            {
                                deviceType = new { type = "string", @enum = new[] { "Light", "DoorLock", "Fan" }, description = "Loại thiết bị" },
                                action = new { type = "string", @enum = new[] { "on", "off" }, description = "Hành động (on/off)" }
                            },
                            required = new[] { "deviceType", "action" }
                        }
                    },
                    new
                    {
                        name = "query_sensor",
                        description = "Truy vấn thông tin từ cảm biến (Nhiệt độ, Độ ẩm, Chuyển động).",
                        parameters = new
                        {
                            type = "object",
                            properties = new
                            {
                                sensorType = new { type = "string", @enum = new[] { "Temperature", "Humidity", "Motion" }, description = "Loại cảm biến" }
                            },
                            required = new[] { "sensorType" }
                        }
                    }
                }
            }
        };

        var requestBody = new
        {
            contents = new[]
            {
                new
                {
                    parts = new object[]
                    {
                        new { text = text } // CHỈ GỬI TEXT
                    }
                }
            },
            tools = tools,
            tool_config = new { function_calling_config = new { mode = "AUTO" } },
            system_instruction = new
            {
                parts = new[] { new { text = "Bạn là trợ lý ảo SmartHome. Hãy phản hồi thân thiện và thực hiện yêu cầu điều khiển thiết bị." } }
            }
        };

        var response = await httpClient.PostAsJsonAsync(url, requestBody);
        if (!response.IsSuccessStatusCode)
        {
            _logger.LogError("Gemini Text API Error: {Error}", await response.Content.ReadAsStringAsync());
            return new { message = "Lỗi kết nối AI" };
        }

        var root = await response.Content.ReadFromJsonAsync<JsonElement>();
        var parts = root.GetProperty("candidates")[0].GetProperty("content").GetProperty("parts");

        foreach (var part in parts.EnumerateArray())
        {
            if (part.TryGetProperty("functionCall", out var functionCall))
            {
                var functionName = functionCall.GetProperty("name").GetString();
                var args = functionCall.GetProperty("args");

                if (functionName == "control_device")
                {
                    string dType = args.GetProperty("deviceType").GetString();
                    string action = args.GetProperty("action").GetString();
                    return await ExecuteDeviceAction(dType, action, userId);
                }
                if (functionName == "query_sensor")
                {
                    string sType = args.GetProperty("sensorType").GetString();
                    return await ExecuteQuery(sType, userId);
                }
            }
            if (part.TryGetProperty("text", out var responseText))
            {
                string msg = responseText.GetString() ?? "";
                return new { message = msg, ttsUrl = GenerateTtsUrl(msg) };
            }
        }

        string defaultMsg = "Tôi chưa hiểu ý bạn.";
        return new { message = defaultMsg, ttsUrl = GenerateTtsUrl(defaultMsg) };
    }

    private async Task<object> ExecuteQuery(string sensorType, string? userId)
    {
        string deviceType = sensorType == "Motion" ? "MotionSensor" : "TemperatureHumiditySensor";
        var device = _deviceService.GetDevices().FirstOrDefault(d => d.Type == deviceType && (string.IsNullOrEmpty(userId) || d.UserID == userId));
        
        if (device == null)
        {
            string m = $"Không tìm thấy cảm biến {sensorType}.";
            return new { message = m, ttsUrl = GenerateTtsUrl(m) };
        }

        var telemetry = _deviceService.GetTelemetryDataByDeviceId(device.ID).OrderByDescending(t => t.Timestamp).FirstOrDefault();
        if (telemetry == null || string.IsNullOrEmpty(telemetry.Body))
        {
            string m = $"Chưa có dữ liệu từ cảm biến {sensorType}.";
            return new { message = m, ttsUrl = GenerateTtsUrl(m) };
        }

        try
        {
            var data = JsonSerializer.Deserialize<JsonElement>(telemetry.Body);
            string msg = "";

            if (sensorType == "Temperature" && data.TryGetProperty("temperature", out var t))
            {
                double val = t.ValueKind == JsonValueKind.String ? double.Parse(t.GetString()!, System.Globalization.CultureInfo.InvariantCulture) : t.GetDouble();
                msg = $"Nhiệt độ hiện tại là {val.ToString("0.0", System.Globalization.CultureInfo.InvariantCulture)} độ C.";
            }
            else if (sensorType == "Humidity" && data.TryGetProperty("humidity", out var h))
            {
                double val = h.ValueKind == JsonValueKind.String ? double.Parse(h.GetString()!, System.Globalization.CultureInfo.InvariantCulture) : h.GetDouble();
                msg = $"Độ ẩm hiện tại là {val.ToString("0.0", System.Globalization.CultureInfo.InvariantCulture)} phần trăm.";
            }
            else if (sensorType == "Motion")
            {
                bool motion = data.TryGetProperty("motion", out var m) && m.GetBoolean();
                msg = motion ? "Phát hiện có chuyển động trong phòng." : "Không có chuyển động nào được ghi nhận.";
            }
            else
            {
                msg = $"Dữ liệu cảm biến {sensorType} là: {telemetry.Body}";
            }

            return new { message = msg, ttsUrl = GenerateTtsUrl(msg) };
        }
        catch (Exception)
        {
            string m = "Lỗi khi đọc dữ liệu cảm biến.";
            return new { message = m, ttsUrl = GenerateTtsUrl(m) };
        }
    }

    [HttpGet("tts")]
    public async Task<IActionResult> GetTts([FromQuery] string text)
    {
        if (string.IsNullOrEmpty(text)) return BadRequest();
        try
        {
            using var httpClient = new HttpClient();
            httpClient.DefaultRequestHeaders.UserAgent.ParseAdd("Mozilla/5.0");
            var url = $"https://translate.google.com/translate_tts?ie=UTF-8&q={Uri.EscapeDataString(text)}&tl=vi&client=tw-ob";
            var audioBytes = await httpClient.GetByteArrayAsync(url);
            return File(audioBytes, "audio/mpeg");
        }
        catch (Exception) { return StatusCode(500); }
    }

    private async Task<object> ExecuteDeviceAction(string deviceType, string action, string? userId)
    {
        var device = _deviceService.GetDevices().FirstOrDefault(d => d.Type == deviceType && (string.IsNullOrEmpty(userId) || d.UserID == userId));
        if (device == null)
        {
            string m = $"Không tìm thấy thiết bị {deviceType}.";
            return new { message = m, ttsUrl = GenerateTtsUrl(m) };
        }

        bool targetState = action == "on";
        bool currentState = device.Status?.ToLower() == "on";
        
        if (currentState == targetState)
        {
            string dn = deviceType == "Light" ? "Đèn" : "Cửa";
            string m = (deviceType == "DoorLock") 
                ? (targetState ? "Cửa đã được khóa rồi." : "Cửa đã được mở rồi.")
                : (targetState ? "Đèn đã bật rồi." : "Đèn đã tắt rồi.");
            return new { message = m, ttsUrl = GenerateTtsUrl(m) };
        }

        string commandMethod = (deviceType == "DoorLock") ? (targetState ? "lock" : "unlock") : "setLedStatus";
        object commandParams = (deviceType == "DoorLock") ? new { } : (targetState ? 1 : 0);

        try
        {
            var command = JsonSerializer.Serialize(new { method = commandMethod, @params = commandParams });
            _thingsboardService.ControlDevice(device.ID, command);
            
            device.Status = targetState ? "on" : "off";
            _deviceService.EditDevice(device);

            string msg = deviceType switch
            {
                "Light" => targetState ? "Đã bật đèn." : "Đã tắt đèn.",
                "DoorLock" => targetState ? "Đã khóa cửa." : "Đã mở cửa.",
                _ => "Yêu cầu đã được thực hiện."
            };

            return new { message = msg, ttsUrl = GenerateTtsUrl(msg) };
        }
        catch (Exception)
        {
            string m = "Có lỗi xảy ra khi điều khiển.";
            return new { message = m, ttsUrl = GenerateTtsUrl(m) };
        }
    }

    private byte[] AddWavHeader(byte[] pcmData, int sampleRate, int bitsPerSample, int channels)
    {
        int byteRate = sampleRate * channels * bitsPerSample / 8;
        int blockAlign = channels * bitsPerSample / 8;
        using var ms = new MemoryStream();
        using var writer = new BinaryWriter(ms);
        writer.Write(new char[] { 'R', 'I', 'F', 'F' });
        writer.Write(36 + pcmData.Length);
        writer.Write(new char[] { 'W', 'A', 'V', 'E' });
        writer.Write(new char[] { 'f', 'm', 't', ' ' });
        writer.Write(16);
        writer.Write((short)1);
        writer.Write((short)channels);
        writer.Write(sampleRate);
        writer.Write(byteRate);
        writer.Write((short)blockAlign);
        writer.Write((short)bitsPerSample);
        writer.Write(new char[] { 'd', 'a', 't', 'a' });
        writer.Write(pcmData.Length);
        writer.Write(pcmData);
        return ms.ToArray();
    }
}
