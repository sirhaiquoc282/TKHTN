using Microsoft.Extensions.Configuration;
using Microsoft.Extensions.Logging;
using Services.Services;
using Services.Thingsboard_Services;
using System.Net.Http.Json;
using System.Net.WebSockets;
using System.Text;
using System.Text.Json;
using Whisper.net;

namespace Services.Services_Impl;

public class AssistantService : IAssistantService
{
    private readonly IConfiguration _configuration;
    private readonly ILogger<AssistantService> _logger;
    private readonly IDeviceService _deviceService;
    private readonly IThingsboardService _thingsboardService;
    private readonly string _modelPath;
    private string? _baseUrl;
    private static WhisperFactory? _factory;
    private static readonly object _lock = new object();

    public AssistantService(
        IConfiguration configuration,
        ILogger<AssistantService> logger,
        IDeviceService deviceService,
        IThingsboardService thingsboardService)
    {
        _configuration = configuration;
        _logger = logger;
        _deviceService = deviceService;
        _thingsboardService = thingsboardService;
        _modelPath = Path.Combine(Directory.GetCurrentDirectory(), "Models", "ggml-base.bin");
    }

    public async Task ProcessAssistantStream(WebSocket webSocket, string? userId = null, string? baseUrl = null)
    {
        _baseUrl = baseUrl;
        var buffer = new byte[1024 * 4];
        using var audioMs = new MemoryStream();
        
        try
        {
            while (webSocket.State == WebSocketState.Open)
            {
                var result = await webSocket.ReceiveAsync(new ArraySegment<byte>(buffer), CancellationToken.None);
                
                if (result.MessageType == WebSocketMessageType.Binary)
                {
                    audioMs.Write(buffer, 0, result.Count);
                }
                else if (result.MessageType == WebSocketMessageType.Text)
                {
                    string msg = Encoding.UTF8.GetString(buffer, 0, result.Count);
                    if (msg == "FINISH") 
                    {
                        if (audioMs.Length > 2000)
                        {
                            _logger.LogInformation("Processing audio segment: {Size} bytes", audioMs.Length);
                            byte[] audioBytes = audioMs.ToArray();
                            
                            string transcribedText = await SpeechToTextLocal(audioBytes);
                            _logger.LogInformation("[Assistant] Transcription: {Text}", transcribedText);

                            string lowerText = transcribedText.ToLower().Trim();
                            bool hasWakeWord = IsWakeWordDetected(lowerText);

                            object finalResult;
                            if (hasWakeWord)
                            {
                                finalResult = await HandleGeminiText(transcribedText, userId);
                            }
                            else
                            {
                                finalResult = new { message = "", ttsUrl = "", transcription = transcribedText };
                            }

                            string jsonResponse = JsonSerializer.Serialize(finalResult);
                            var responseBytes = Encoding.UTF8.GetBytes(jsonResponse);
                            await webSocket.SendAsync(new ArraySegment<byte>(responseBytes), WebSocketMessageType.Text, true, CancellationToken.None);
                        }
                        
                        audioMs.SetLength(0);
                        audioMs.Position = 0;
                    }
                }
                else if (result.MessageType == WebSocketMessageType.Close)
                {
                    break;
                }
            }
        }
        catch (Exception ex)
        {
            _logger.LogError(ex, "Error in AssistantStream processing");
        }
    }

    private bool IsWakeWordDetected(string text)
    {
        string[] wakeWords = { "smarthome", "smart home", "smar home", "mắt h", "mắt hô", "mắc h", "ma t", "mát h" };
        return wakeWords.Any(w => text.Contains(w));
    }

    private async Task<string> SpeechToTextLocal(byte[] pcmData)
    {
        try {
            if (!File.Exists(_modelPath)) return "Error: Model not found";
            
            // Chuyển sang float để xử lý
            short[] samples = new short[pcmData.Length / 2];
            Buffer.BlockCopy(pcmData, 0, samples, 0, pcmData.Length);
            
            float[] floatSamples = new float[samples.Length];
            float max = 0;
            double sumSq = 0;
            for (int i = 0; i < samples.Length; i++) {
                floatSamples[i] = samples[i] / 32768f;
                float abs = Math.Abs(floatSamples[i]);
                if (abs > max) max = abs;
                sumSq += floatSamples[i] * floatSamples[i];
            }
            
            double rms = Math.Sqrt(sumSq / floatSamples.Length);
            _logger.LogInformation("[Audio] Peak: {Max:F4}, RMS: {RMS:F4}", max, rms);

            if (max < 0.001) {
                _logger.LogWarning("[Audio] Tín hiệu quá nhỏ, bỏ qua.");
                return "";
            }

            // Chuẩn hóa và lọc High-pass đơn giản (loại bỏ nhiễu nền tần số thấp)
            float alpha = 0.95f;
            float lastSample = 0;
            float targetMax = 0.8f;
            float boost = (max > 0) ? (targetMax / max) : 1.0f;
            // Giới hạn boost tối đa 10x để tránh rè
            if (boost > 10.0f) boost = 10.0f;

            byte[] processedPcm = new byte[pcmData.Length];
            for (int i = 0; i < floatSamples.Length; i++) {
                // High-pass
                float highPassed = floatSamples[i] - alpha * lastSample;
                lastSample = floatSamples[i];
                // Boost & Normalize
                short s = (short)Math.Clamp(highPassed * boost * 32767, -32768, 32767);
                processedPcm[i * 2] = (byte)(s & 0xff);
                processedPcm[i * 2 + 1] = (byte)(s >> 8);
            }

            if (_factory == null) {
                lock (_lock) {
                    if (_factory == null) _factory = WhisperFactory.FromPath(_modelPath);
                }
            }
            
            using var processor = _factory.CreateBuilder().WithLanguage("vi").Build();
            byte[] wavData = AddWavHeader(processedPcm, 16000, 16, 1);
            
            var resultText = "";
            await foreach (var result in processor.ProcessAsync(new MemoryStream(wavData))) {
                string text = result.Text.Trim();
                // Loại bỏ hallucinations
                if (text.Contains("cảm ơn") && text.Length < 15) continue; 
                if (text.StartsWith("(") && text.EndsWith(")")) continue;
                if (text.Length < 2) continue;
                resultText += text + " ";
            }
            return resultText.Trim();
        } catch (Exception ex) {
            _logger.LogError(ex, "Whisper STT Error");
            return ""; 
        }
    }

    private async Task<object> HandleGeminiText(string text, string? userId)
    {
        var apiKey = _configuration["GeminiApiKey"];
        if (string.IsNullOrEmpty(apiKey)) return new { message = "Lỗi: Chưa cấu hình Gemini API Key." };

        using var httpClient = new HttpClient();
        httpClient.Timeout = TimeSpan.FromSeconds(30);
        var url = $"https://generativelanguage.googleapis.com/v1beta/models/gemini-2.0-flash:generateContent?key={apiKey}";

        var tools = new object[]
        {
            new {
                function_declarations = new object[] {
                    new {
                        name = "control_device",
                        description = "Điều khiển thiết bị bật/tắt hoặc đóng/mở (Đèn, Khóa cửa, Quạt).",
                        parameters = new {
                            type = "object",
                            properties = new {
                                deviceType = new { type = "string", @enum = new[] { "Light", "DoorLock", "Fan" } },
                                action = new { type = "string", @enum = new[] { "on", "off" } }
                            },
                            required = new[] { "deviceType", "action" }
                        }
                    },
                    new {
                        name = "query_sensor",
                        description = "Truy vấn thông tin từ cảm biến (Nhiệt độ, Độ ẩm, Chuyển động).",
                        parameters = new {
                            type = "object",
                            properties = new {
                                sensorType = new { type = "string", @enum = new[] { "Temperature", "Humidity", "Motion" } }
                            },
                            required = new[] { "sensorType" }
                        }
                    }
                }
            }
        };

        var requestBody = new {
            contents = new[] { new { parts = new object[] { new { text = text } } } },
            tools = tools,
            tool_config = new { function_calling_config = new { mode = "AUTO" } },
            system_instruction = new { parts = new[] { new { text = "Bạn là trợ lý ảo SmartHome. Hãy phản hồi thân thiện và thực hiện yêu cầu điều khiển thiết bị." } } }
        };

        try {
            var response = await httpClient.PostAsJsonAsync(url, requestBody);
            if (!response.IsSuccessStatusCode) return new { message = "Lỗi kết nối AI (Gemini)." };

            var root = await response.Content.ReadFromJsonAsync<JsonElement>();
            var candidates = root.GetProperty("candidates");
            if (candidates.GetArrayLength() == 0) return new { message = "AI không đưa ra câu trả lời." };

            var parts = candidates[0].GetProperty("content").GetProperty("parts");

            foreach (var part in parts.EnumerateArray())
            {
                if (part.TryGetProperty("functionCall", out var functionCall))
                {
                    var functionName = functionCall.GetProperty("name").GetString();
                    var args = functionCall.GetProperty("args");
                    if (functionName == "control_device") 
                        return await ExecuteDeviceAction(args.GetProperty("deviceType").GetString()!, args.GetProperty("action").GetString()!, userId);
                    if (functionName == "query_sensor") 
                        return await ExecuteQuery(args.GetProperty("sensorType").GetString()!, userId);
                }
                if (part.TryGetProperty("text", out var responseText)) 
                {
                    var msg = responseText.GetString() ?? "Tôi không hiểu.";
                    return new { message = msg, ttsUrl = GenerateTtsUrl(msg), transcription = text };
                }
            }
        } catch (Exception ex) {
            _logger.LogError(ex, "Gemini API Error");
        }
        return new { message = "Có lỗi xảy ra khi xử lý AI.", ttsUrl = GenerateTtsUrl("Có lỗi xảy ra khi xử lý AI."), transcription = text };
    }

    private async Task<object> ExecuteQuery(string sensorType, string? userId)
    {
        string deviceType = sensorType == "Motion" ? "MotionSensor" : "TemperatureHumiditySensor";
        var devices = _deviceService.GetDevices();
        var device = devices.FirstOrDefault(d => d.Type == deviceType && (string.IsNullOrEmpty(userId) || d.UserID == userId));
        
        if (device == null) return new { message = $"Không tìm thấy cảm biến {sensorType}." };

        var telemetryList = _deviceService.GetTelemetryDataByDeviceId(device.ID);
        var telemetry = telemetryList.OrderByDescending(t => t.Timestamp).FirstOrDefault();
        
        if (telemetry == null || string.IsNullOrEmpty(telemetry.Body)) return new { message = $"Chưa có dữ liệu từ cảm biến {sensorType}." };

        try {
            var data = JsonSerializer.Deserialize<JsonElement>(telemetry.Body);
            string msg = sensorType switch {
                "Temperature" when data.TryGetProperty("temperature", out var t) => 
                    $"Nhiệt độ hiện tại là {(t.ValueKind == JsonValueKind.String ? double.Parse(t.GetString()!, System.Globalization.CultureInfo.InvariantCulture) : t.GetDouble()).ToString("0.0", System.Globalization.CultureInfo.InvariantCulture)} độ C.",
                "Humidity" when data.TryGetProperty("humidity", out var h) => 
                    $"Độ ẩm hiện tại là {(h.ValueKind == JsonValueKind.String ? double.Parse(h.GetString()!, System.Globalization.CultureInfo.InvariantCulture) : h.GetDouble()).ToString("0.0", System.Globalization.CultureInfo.InvariantCulture)} phần trăm.",
                "Motion" => (data.TryGetProperty("motion", out var m) && m.GetBoolean()) ? "Phát hiện có chuyển động." : "Không có chuyển động.",
                _ => $"Dữ liệu cảm biến {sensorType} là: {telemetry.Body}"
            };
            return new { message = msg, ttsUrl = GenerateTtsUrl(msg) };
        } catch { return new { message = "Lỗi khi đọc dữ liệu cảm biến." }; }
    }

    private async Task<object> ExecuteDeviceAction(string deviceType, string action, string? userId)
    {
        var devices = _deviceService.GetDevices();
        var device = devices.FirstOrDefault(d => d.Type == deviceType && (string.IsNullOrEmpty(userId) || d.UserID == userId));
        
        if (device == null) return new { message = $"Không tìm thấy thiết bị {deviceType}." };

        bool targetState = action == "on";
        string commandMethod = (deviceType == "DoorLock") ? (targetState ? "lock" : "unlock") : "setLedStatus";
        object commandParams = (deviceType == "DoorLock") ? new { } : (targetState ? 1 : 0);

        try {
            var command = JsonSerializer.Serialize(new { method = commandMethod, @params = commandParams });
            _thingsboardService.ControlDevice(device.ID, command);
            
            device.Status = targetState ? "on" : "off";
            _deviceService.EditDevice(device);
            
            string msg = deviceType switch
            {
                "Light" => targetState ? "Đã bật đèn." : "Đã tắt đèn.",
                "DoorLock" => targetState ? "Đã khóa cửa." : "Đã mở cửa.",
                _ => targetState ? "Đã bật thiết bị." : "Đã tắt thiết bị."
            };
            return new { message = msg, ttsUrl = GenerateTtsUrl(msg) };
        } catch { return new { message = "Lỗi khi điều khiển thiết bị qua ThingsBoard." }; }
    }

    private string GenerateTtsUrl(string text)
    {
        if (string.IsNullOrEmpty(text)) return "";
        return $"{_baseUrl}/api/assistant/audio/tts?text={Uri.EscapeDataString(text)}";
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
