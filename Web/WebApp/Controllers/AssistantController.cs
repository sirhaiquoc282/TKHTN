using Microsoft.AspNetCore.Authorization;
using Microsoft.AspNetCore.Mvc;
using Mscc.GenerativeAI;
using System.Text.RegularExpressions;
using Services.Services;
using Services.Thingsboard_Services;
using DAO.BaseModels;
using System.Text.Json;

namespace WebApp.Controllers;

/// <summary>
/// AI Assistant Controller - Gemini Chatbot for voice commands with device state awareness
/// </summary>
[ApiController]
[Route("api/[controller]")]
public class AssistantController : ControllerBase
{
    private readonly IConfiguration _configuration;
    private readonly ILogger<AssistantController> _logger;
    private readonly IDeviceService _deviceService;
    private readonly IThingsboardService _thingsboardService;
    private readonly IRoomService _roomService;
    private readonly IHouseService _houseService;

    public AssistantController(
        IConfiguration configuration, 
        ILogger<AssistantController> logger,
        IDeviceService deviceService,
        IThingsboardService thingsboardService,
        IRoomService roomService,
        IHouseService houseService)
    {
        _configuration = configuration;
        _logger = logger;
        _deviceService = deviceService;
        _thingsboardService = thingsboardService;
        _roomService = roomService;
        _houseService = houseService;
    }

    [HttpPost]
    [AllowAnonymous]
    public async Task<IActionResult> Ask([FromBody] AssistantRequest request)
    {
        if (string.IsNullOrWhiteSpace(request.Text))
        {
            return BadRequest(new { error = "Text is required" });
        }

        try
        {
            _logger.LogInformation("Processing Assistant Request: {Text}, User: {UserId}", request.Text, request.UserId);
            var result = await HandleGeminiWithTools(request.Text, request.UserId);
            
            return Ok(new
            {
                question = request.Text,
                assistant = result
            });
        }
        catch (Exception ex)
        {
            _logger.LogError(ex, "Error processing assistant request");
            return StatusCode(500, new { error = ex.Message });
        }
    }

    private async Task<object> HandleGeminiWithTools(string text, string? userId)
    {
        var apiKey = _configuration["GeminiApiKey"];
        if (string.IsNullOrEmpty(apiKey))
        {
            return new { message = "Xin lỗi, hệ thống AI chưa được cấu hình khóa API." };
        }

        using var httpClient = new HttpClient();
        // Using gemini-2.5-flash as it has separate quota available in late 2025
        var url = $"https://generativelanguage.googleapis.com/v1beta/models/gemini-2.5-flash:generateContent?key={apiKey}";
        // Using a long timeout for the 2.5 models as they might involve thinking/complex processing
        httpClient.Timeout = TimeSpan.FromSeconds(30);

        // 1. Define Tools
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
                        description = "Hỏi thông tin từ cảm biến (Nhiệt độ, Độ ẩm, Chuyển động).",
                        parameters = new
                        {
                            type = "object",
                            properties = new
                            {
                                sensorType = new { type = "string", @enum = new[] { "Temperature", "Humidity", "PIR" }, description = "Loại cảm biến" }
                            },
                            required = new[] { "sensorType" }
                        }
                    }
                }
            }
        };

        // 2. Prepare Request with System Instruction
        var requestBody = new
        {
            contents = new[] { new { parts = new[] { new { text = text } } } },
            tools = tools,
            tool_config = new { function_calling_config = new { mode = "AUTO" } },
            system_instruction = new
            {
                parts = new[]
                {
                    new
                    {
                        text = "Bạn là một trợ lý ảo thông minh toàn diện. Bạn có thể giúp người dùng điều khiển nhà thông minh (Smarthome) thông qua các công cụ được cung cấp, ĐỒNG THỜI bạn cũng là một chuyên gia kiến thức có thể trả lời mọi câu hỏi về đời sống, khoa học, xã hội, toán học, văn hóa... Đừng bao giờ nói rằng bạn chỉ giới hạn ở việc điều khiển thiết bị. Hãy trả lời thân thiện bằng tiếng Việt."
                    }
                }
            }
        };

        var response = await httpClient.PostAsJsonAsync(url, requestBody);
        if (!response.IsSuccessStatusCode)
        {
            var errorBody = await response.Content.ReadAsStringAsync();
            _logger.LogError("Gemini API Error: {StatusCode} - {Error}", response.StatusCode, errorBody);
            return new { message = "Xin lỗi, hiện tại tôi không thể kết nối tới máy chủ AI." };
        }

        var root = await response.Content.ReadFromJsonAsync<JsonElement>();
        var candidates = root.GetProperty("candidates");
        if (candidates.GetArrayLength() == 0) return new { message = "AI không phản hồi." };
        
        var parts = candidates[0].GetProperty("content").GetProperty("parts");

        // 3. Handle Response (Text or Tool Call)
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
                    return await ExecuteAction(dType, action, userId);
                }
                else if (functionName == "query_sensor")
                {
                    string sType = args.GetProperty("sensorType").GetString();
                    return await ExecuteQuery(sType, userId);
                }
            }
            
            if (part.TryGetProperty("text", out var responseText))
            {
                return new { message = responseText.GetString() };
            }
        }

        return new { message = "Tôi chưa hiểu ý bạn, hãy thử lại nhé!" };
    }

    private async Task<object> ExecuteAction(string deviceType, string action, string? userId)
    {
        var device = FindDeviceByType(deviceType, userId);
        if (device == null) return new { message = $"Không tìm thấy thiết bị {deviceType}." };

        var activationError = CheckDeviceActivation(device);
        if (activationError != null) return new { message = activationError };

        bool targetState = action == "on";
        
        // --- CHECK STATE FROM LOCAL DATABASE (more consistent than ThingsBoard telemetry) ---
        bool currentState = device.Status?.ToLower() == "on";
        
        if (currentState == targetState) {
            string deviceName = deviceType switch {
                "Light" => "Đèn",
                "DoorLock" => "Cửa",
                "Fan" => "Quạt",
                _ => deviceType
            };
            return new { message = targetState ? $"{deviceName} đã bật rồi." : $"{deviceName} đã tắt rồi." };
        }

        // --- COMMAND MAPPING ---
        string commandMethod;
        object commandParams;

        if (deviceType == "DoorLock")
        {
            commandMethod = targetState ? "lock" : "unlock";
            commandParams = new { };
        }
        else if (deviceType == "Fan")
        {
            commandMethod = "setFanStatus";
            commandParams = targetState ? 1 : 0;
        }
        else // Light or default
        {
            commandMethod = "setLedStatus";
            commandParams = targetState ? 1 : 0;
        }

        try
        {
            var command = JsonSerializer.Serialize(new { method = commandMethod, @params = commandParams });
            _thingsboardService.ControlDevice(device.ID, command);
            
            // === CẬP NHẬT STATUS VÀO DATABASE ===
            // Để web UI đồng bộ với trạng thái thực tế
            string newStatus = targetState ? "on" : "off";
            if (device.Status != newStatus)
            {
                device.Status = newStatus;
                _deviceService.EditDevice(device);
                _logger.LogInformation("Assistant: Updated device {DeviceId} status to {Status}", device.ID, newStatus);
            }

            string msg = deviceType switch
            {
                "Light" => targetState ? "Đã bật đèn." : "Đã tắt đèn.",
                "DoorLock" => targetState ? "Đã khóa cửa." : "Đã mở cửa.",
                "Fan" => targetState ? "Đã bật quạt." : "Đã tắt quạt.",
                _ => "Yêu cầu đã được thực hiện."
            };

            return new
            {
                action = action,
                deviceType = deviceType,
                message = msg,
                command = new { method = commandMethod, @params = commandParams }
            };
        }
        catch (Exception ex)
        {
            _logger.LogError(ex, "Error executing action {Action} on {Type}", action, deviceType);
            return new { message = "Có lỗi xảy ra khi điều khiển thiết bị." };
        }
    }

    private async Task<object> ExecuteQuery(string sensorType, string? userId)
    {
        string tbType = sensorType == "PIR" ? "MotionSensor" : "TemperatureHumiditySensor";
        var device = FindDeviceByType(tbType, userId);
        if (device == null) return new { message = $"Không tìm thấy cảm biến {sensorType}." };

        string key = sensorType switch
        {
            "Temperature" => "temperature",
            "Humidity" => "humidity",
            "PIR" => "motion",
            _ => "status"
        };

        var tbResponse = _thingsboardService.GetLatestTelemetry(device.TbDeviceId);
        double? val = ParseTelemetryValue(tbResponse, key);

        if (!val.HasValue) return new { message = "Cảm biến chưa gửi dữ liệu mới." };

        string msg = sensorType switch
        {
            "Temperature" => $"Nhiệt độ hiện tại là {val.Value.ToString("F1", System.Globalization.CultureInfo.InvariantCulture)}°C.",
            "Humidity" => $"Độ ẩm hiện tại là {val.Value.ToString("F1", System.Globalization.CultureInfo.InvariantCulture)}%.",
            "PIR" => val > 0 ? "Phát hiện có người!" : "Hiện không có ai.",
            _ => "Dữ liệu cảm biến không khả dụng."
        };

        return new { message = msg };
    }

    /// <summary>
    /// Find first device by type for the user
    /// </summary>
    private Device? FindDeviceByType(string deviceType, string? userId)
    {
        try
        {
            IEnumerable<Device> devices;
            
            if (!string.IsNullOrEmpty(userId))
            {
                devices = _deviceService.GetDevicesByUserId(userId);
            }
            else
            {
                devices = _deviceService.GetDevices();
            }

            return devices.FirstOrDefault(d => d.Type != null && d.Type.Equals(deviceType, StringComparison.OrdinalIgnoreCase));
        }
        catch (Exception ex)
        {
            _logger.LogError(ex, "Error finding device by type {DeviceType}", deviceType);
            return null;
        }
    }

    /// <summary>
    /// Get real-time state from ThingsBoard
    /// </summary>
    private bool? GetRealTimeDeviceState(Device device, string key)
    {
        try
        {
            var telemetry = _thingsboardService.GetLatestTelemetry(device.TbDeviceId);
            double? val = ParseTelemetryValue(telemetry, key);
            return val.HasValue ? val.Value > 0 : null;
        }
        catch
        {
            return null;
        }
    }

    /// <summary>
    /// Helper to parse ThingsBoard telemetry JSON response
    /// </summary>
    private double? ParseTelemetryValue(JsonElement root, string key)
    {
        try
        {
            if (root.ValueKind == JsonValueKind.Undefined) return null;
            if (root.TryGetProperty(key, out var prop) && prop.ValueKind == JsonValueKind.Array && prop.GetArrayLength() > 0)
            {
                var valElement = prop[0].GetProperty("value");
                if (valElement.ValueKind == JsonValueKind.True) return 1.0;
                if (valElement.ValueKind == JsonValueKind.False) return 0.0;
                if (valElement.ValueKind == JsonValueKind.Number) return valElement.GetDouble();
                if (valElement.ValueKind == JsonValueKind.String)
                {
                    string s = valElement.GetString()?.ToLower();
                    if (s == "true" || s == "on" || s == "1") return 1.0;
                    if (s == "false" || s == "off" || s == "0") return 0.0;
                    if (double.TryParse(s, System.Globalization.NumberStyles.Any, System.Globalization.CultureInfo.InvariantCulture, out var d)) return d;
                }
            }
            return null;
        }
        catch
        {
            return null;
        }
    }

    /// <summary>
    /// Get latest telemetry value for a specific key from JSON Body (Backward compatibility)
    /// </summary>
    private double? GetLatestTelemetryValue(int deviceId, string key)
    {
        try
        {
            var telemetryData = _deviceService.GetTelemetryDataByDeviceId(deviceId);
            var latest = telemetryData
                .OrderByDescending(t => t.Timestamp)
                .FirstOrDefault();

            if (latest == null || string.IsNullOrEmpty(latest.Body))
                return null;

            // Parse JSON Body
            var jsonDoc = JsonDocument.Parse(latest.Body);
            // Try as direct property
            if (jsonDoc.RootElement.TryGetProperty(key, out var property))
                return ExtractDouble(property);
            
            // Try as legacy command formats {"method":"...","params":{"key":val}} or {"method":"...","params":val}
            if (jsonDoc.RootElement.TryGetProperty("params", out var paramsProp))
            {
                if (paramsProp.ValueKind == JsonValueKind.Object && paramsProp.TryGetProperty(key, out var subProp))
                    return ExtractDouble(subProp);
                if (paramsProp.ValueKind != JsonValueKind.Object && paramsProp.ValueKind != JsonValueKind.Array)
                    return ExtractDouble(paramsProp);
            }

            return null;
        }
        catch (Exception ex)
        {
            _logger.LogError(ex, "Error getting telemetry for device {DeviceId}, key {Key}", deviceId, key);
            return null;
        }
    }

    private double? ExtractDouble(JsonElement el)
    {
        if (el.ValueKind == JsonValueKind.Number) return el.GetDouble();
        if (el.ValueKind == JsonValueKind.True) return 1.0;
        if (el.ValueKind == JsonValueKind.False) return 0.0;
        if (el.ValueKind == JsonValueKind.String)
        {
            string s = el.GetString()?.ToLower();
            if (s == "true" || s == "on" || s == "1") return 1.0;
            if (s == "false" || s == "off" || s == "0") return 0.0;
            if (double.TryParse(s, System.Globalization.NumberStyles.Any, System.Globalization.CultureInfo.InvariantCulture, out var d)) return d;
        }
        return null;
    }

    /// <summary>
    /// Kiểm tra xem device có thuộc house/room đã được kích hoạt không
    /// Returns null nếu OK, hoặc message lỗi nếu chưa kích hoạt
    /// </summary>
    private string? CheckDeviceActivation(Device device)
    {
        try
        {
            // Nếu device không thuộc room nào thì allow
            if (device.RoomID == null)
                return null;

            // Lấy thông tin Room
            var room = _roomService.GetRoomById((int)device.RoomID);
            if (room == null)
                return null;

            // Kiểm tra Room có được kích hoạt không
            if (!room.IsActive)
            {
                return $"Phòng {room.Name ?? "này"} chưa được kích hoạt. Vui lòng bật phòng trước.";
            }

            // Kiểm tra House có được kích hoạt không
            if (room.HouseID.HasValue)
            {
                var house = _houseService.GetHouseById(room.HouseID.Value);
                if (house != null && !house.IsActive)
                {
                    return $"Nhà {house.Name ?? "này"} chưa được kích hoạt. Vui lòng bật nhà trước.";
                }
            }

            return null; // OK, đã kích hoạt
        }
        catch (Exception ex)
        {
            _logger.LogError(ex, "Error checking device activation for device {DeviceId}", device.ID);
            return null; // Cho phép nếu không check được
        }
    }
}

public class AssistantRequest
{
    public string Text { get; set; } = "";
    public string? UserId { get; set; }
}
