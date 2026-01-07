using System.Net.WebSockets;

namespace Services.Services;

public interface IAssistantService
{
    Task ProcessAssistantStream(WebSocket webSocket, string? userId = null, string? baseUrl = null);
}
