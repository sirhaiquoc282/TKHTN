using Microsoft.AspNetCore.Mvc;
using Microsoft.Extensions.Logging;
using Services.Services;
using Services.Thingsboard_Services;
using System.Net.WebSockets;
using System.Text;
using System.Text.Json;
using Whisper.net;

namespace WebApp.Controllers;

[ApiController]
[Route("api/assistant/stream")]
public class AssistantStreamController : ControllerBase
{
    private readonly ILogger<AssistantStreamController> _logger;
    private readonly IAssistantService _assistantService;

    public AssistantStreamController(
        ILogger<AssistantStreamController> logger,
        IAssistantService assistantService)
    {
        _logger = logger;
        _assistantService = assistantService;
    }

    [HttpGet]
    public async Task Get()
    {
        if (HttpContext.WebSockets.IsWebSocketRequest)
        {
            using var webSocket = await HttpContext.WebSockets.AcceptWebSocketAsync();
            _logger.LogInformation("WebSocket connection established from {Ip}", HttpContext.Connection.RemoteIpAddress);
            
            // Lấy userId nếu người dùng đã đăng nhập (tuỳ chọn cho các tính năng cá nhân hóa)
            string? userId = User.Identity?.IsAuthenticated == true ? 
                User.FindFirst(System.Security.Claims.ClaimTypes.NameIdentifier)?.Value : null;

            string baseUrl = $"{Request.Scheme}://{Request.Host}";
            await _assistantService.ProcessAssistantStream(webSocket, userId, baseUrl);
        }
        else
        {
            HttpContext.Response.StatusCode = 400;
        }
    }
}
