using System.Net;
using System.Net.Sockets;

namespace FastGithub.Core;

/// <summary>
/// 极简 UDP DNS 服务器。
///
/// 只做三件事：收包 → 交给 handler 处理（可能阻塞几百毫秒）→ 回包。
/// 处理放在线程池里，绝不阻塞收包循环，否则一次冷启动会让整机 DNS 同时卡住。
/// 不实现 TCP 承载：应答恒定在几百字节内（最多 2 条 A + EDNS0），远小于 512，客户端不会退到 TCP。
/// </summary>
public sealed class DnsPacketServer : IAsyncDisposable
{
    private readonly UdpClient _udp;
    private readonly Func<byte[], CancellationToken, Task<byte[]>> _handler;
    private readonly Action<string> _log;
    private readonly SemaphoreSlim _gate = new(24);
    private readonly CancellationTokenSource _cts = new();
    private Task _loop;
    private long _queries;
    private long _answers;

    public IPEndPoint LocalEndPoint { get; }

    /// <summary>构造即绑定；端口被占用会立刻抛 SocketException（调用方负责给出提示）。</summary>
    public DnsPacketServer(IPAddress bindAddress, int port, Func<byte[], CancellationToken, Task<byte[]>> handler, Action<string> log)
    {
        _handler = handler;
        _log = log ?? (_ => { });
        _udp = new UdpClient(new IPEndPoint(bindAddress, port));
        LocalEndPoint = (IPEndPoint)_udp.Client.LocalEndPoint;
    }

    public void Start() => _loop = Task.Run(LoopAsync);

    private async Task LoopAsync()
    {
        while (!_cts.IsCancellationRequested)
        {
            UdpReceiveResult received;
            try
            {
                received = await _udp.ReceiveAsync(_cts.Token);
            }
            catch (OperationCanceledException)
            {
                break;
            }
            catch (ObjectDisposedException)
            {
                break;
            }
            catch (Exception e)
            {
                _log($"DNS 收包异常：{e.Message}");
                continue;
            }

            Interlocked.Increment(ref _queries);
            var packet = received.Buffer;
            var remote = received.RemoteEndPoint;

            _ = Task.Run(async () =>
            {
                await _gate.WaitAsync();
                try
                {
                    var response = await _handler(packet, _cts.Token);
                    if (response != null && response.Length > 0)
                    {
                        await _udp.SendAsync(response, response.Length, remote);
                        Interlocked.Increment(ref _answers);
                    }
                }
                catch (OperationCanceledException)
                {
                }
                catch (Exception e)
                {
                    _log($"DNS 处理异常：{e.Message}");
                }
                finally
                {
                    _gate.Release();
                }
            });
        }
    }

    public long QueryCount => Interlocked.Read(ref _queries);
    public long AnswerCount => Interlocked.Read(ref _answers);

    public async ValueTask DisposeAsync()
    {
        try { _cts.Cancel(); } catch { }
        try { _udp.Dispose(); } catch { }
        if (_loop != null)
        {
            try { await Task.WhenAny(_loop, Task.Delay(1000)); } catch { }
        }
        _gate.Dispose();
        _cts.Dispose();
    }
}
