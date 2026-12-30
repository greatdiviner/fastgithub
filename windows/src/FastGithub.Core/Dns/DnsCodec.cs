namespace FastGithub.Core.Dns;

public sealed class DnsFormatException : Exception
{
    public DnsFormatException(string message) : base(message) { }
}

/// <summary>
/// 极简 DNS 报文编解码：只覆盖本程序需要的子集。
///  - 解析客户端查询（1 个 question，允许带 EDNS0 OPT 以读取 UDP 载荷上限）
///  - 构造 A 记录应答（含 OPT 回显）
///  - 从 DoH 应答中提取 A 记录（正确处理名字压缩指针）
/// 不支持：TCP 承载、DNSSEC、CNAME 链式展开（DoH 侧通常已展开）。
/// </summary>
public static class DnsCodec
{
    public const int TypeA = 1;
    public const int TypeAAAA = 28;
    public const int TypeCNAME = 5;
    public const int TypeDNAME = 39;
    public const int TypeRRSIG = 46;
    /// <summary>SVCB / HTTPS：ALPN、ipv4hint、ECH 都挂在这两条记录里。</summary>
    public const int TypeSVCB = 64;
    public const int TypeHTTPS = 65;
    public const int TypeOpt = 41;
    public const int ClassIn = 1;

    public sealed class Query
    {
        public int Id { get; init; }
        public bool RecursionDesired { get; init; }
        public string Name { get; init; }
        public int QType { get; init; }
        /// <summary>原始 question 区段字节（NAME + QTYPE + QCLASS），回包时原样复制。</summary>
        public byte[] QuestionBytes { get; init; }
        public int UdpPayloadSize { get; init; }
        public bool EdnsPresent { get; init; }
    }

    // ---------------------------------------------------------------- 解析查询

    public static Query ParseQuery(byte[] msg, int off = 0, int len = -1)
    {
        if (len < 0) len = msg.Length - off;
        if (len < 12) throw new DnsFormatException("长度不足 12 字节");

        var end = off + len;
        var id = U16(msg, off);
        var flags = U16(msg, off + 2);
        if ((flags & 0x8000) != 0) throw new DnsFormatException("不是查询报文");
        if (U16(msg, off + 4) != 1) throw new DnsFormatException("QDCOUNT != 1");

        var p = off + 12;
        var name = new System.Text.StringBuilder();
        var labels = 0;
        while (true)
        {
            if (p >= end) throw new DnsFormatException("QNAME 越界");
            var l = msg[p] & 0xFF;
            if (l == 0) { p++; break; }
            if ((l & 0xC0) != 0) throw new DnsFormatException("QNAME 使用压缩指针");
            p++;
            if (p + l > end) throw new DnsFormatException("label 越界");
            if (name.Length > 0) name.Append('.');
            name.Append(System.Text.Encoding.ASCII.GetString(msg, p, l));
            p += l;
            if (++labels > 128) throw new DnsFormatException("label 过多");
        }
        if (p + 4 > end) throw new DnsFormatException("缺少 QTYPE");

        var qtype = U16(msg, p);
        var questionStart = off + 12;
        p += 4;
        var questionBytes = msg[questionStart..p];

        // 跳过 AN/NS（查询里通常为 0），再扫描 ADDITIONAL 找 OPT。
        var r = p;
        var skip = U16(msg, off + 6) + U16(msg, off + 8);
        while (skip > 0 && r < end)
        {
            r = SkipName(msg, r, end);
            if (r + 10 > end) break;
            r += 10 + U16(msg, r + 8);
            skip--;
        }

        var udpSize = 512;
        var edns = false;
        var additional = U16(msg, off + 10);
        while (additional > 0 && r < end)
        {
            r = SkipName(msg, r, end);
            if (r + 10 > end) break;
            var type = U16(msg, r);
            var klass = U16(msg, r + 2);
            var rdlen = U16(msg, r + 8);
            if (type == TypeOpt)
            {
                edns = true;
                if (klass > udpSize) udpSize = klass;
            }
            r += 10 + rdlen;
            additional--;
        }

        return new Query
        {
            Id = id,
            RecursionDesired = (flags & 0x0100) != 0,
            Name = name.ToString(),
            QType = qtype,
            QuestionBytes = questionBytes,
            UdpPayloadSize = udpSize,
            EdnsPresent = edns,
        };
    }

    // ---------------------------------------------------------------- 构造应答

    /// <summary>
    /// 构造应答。按 qtype 取地址：A 只接受 4 字节 v4，AAAA 只接受 16 字节 v6；其它类型天然 NODATA。
    /// （1.0.13 起支持 AAAA，Happy Eyeballs 的服务端一侧。）
    /// </summary>
    public static byte[] BuildResponse(Query q, IReadOnlyList<byte[]> ips, int ttl = 60, int rcode = 0)
    {
        IReadOnlyList<byte[]> useIps;
        if (q.QType == TypeA) useIps = ips.Where(b => b != null && b.Length == 4).ToList();
        else if (q.QType == TypeAAAA) useIps = ips.Where(b => b != null && b.Length == 16).ToList();
        else useIps = Array.Empty<byte[]>();
        var optBytes = q.EdnsPresent ? 11 : 0;
        var size = 12 + q.QuestionBytes.Length + optBytes;
        foreach (var ip in useIps) size += 12 + ip.Length;
        var outBuf = new byte[size];
        var p = 0;

        W16(outBuf, p, q.Id); p += 2;
        var flags = 0x8000;                      // QR
        if (q.RecursionDesired) flags |= 0x0100; // RD 回显
        flags |= 0x0080;                         // RA
        flags |= rcode & 0x0F;
        W16(outBuf, p, flags); p += 2;
        W16(outBuf, p, 1); p += 2;                     // QDCOUNT
        W16(outBuf, p, useIps.Count); p += 2;          // ANCOUNT
        W16(outBuf, p, 0); p += 2;                     // NSCOUNT
        W16(outBuf, p, q.EdnsPresent ? 1 : 0); p += 2; // ARCOUNT

        Buffer.BlockCopy(q.QuestionBytes, 0, outBuf, p, q.QuestionBytes.Length);
        p += q.QuestionBytes.Length;

        foreach (var ip in useIps)
        {
            outBuf[p++] = 0xC0;   // 名字压缩指针 → 指向 offset 12
            outBuf[p++] = 0x0C;
            W16(outBuf, p, q.QType); p += 2;
            W16(outBuf, p, ClassIn); p += 2;
            W32(outBuf, p, (uint)ttl); p += 4;
            W16(outBuf, p, ip.Length); p += 2;
            Buffer.BlockCopy(ip, 0, outBuf, p, ip.Length); p += ip.Length;
        }

        if (q.EdnsPresent)
        {
            outBuf[p++] = 0;                  // root name
            W16(outBuf, p, TypeOpt); p += 2;
            W16(outBuf, p, 1232); p += 2;     // 我方 UDP 载荷上限
            W32(outBuf, p, 0); p += 4;
            W16(outBuf, p, 0); p += 2;
        }

        return outBuf;
    }

    /// <summary>
    /// 本地"这个类型没有记录"应答（NODATA）：question 原样回显、ANCOUNT=0。
    /// rcode=0 用于 SVCB/HTTPS 抑制，rcode=2（SERVFAIL）用于上游全挂时让客户端立刻换路。
    /// </summary>
    public static byte[] BuildEmpty(Query q, int rcode = 0) =>
        BuildResponse(q, Array.Empty<byte[]>(), 0, rcode);

    /// <summary>
    /// 判断 resp 是不是"对 q 的应答"，而不是路上塞进来的伪造包。
    /// 明文 53 的注入分两层：离路线靠猜事务 ID（ID + question 比对即可挡），在路线能镜像 ID，
    /// 只能靠区段自洽挡——应答的每条 RR 必须是查询类型本身，或 CNAME/DNAME/RRSIG 这类合法中继。
    /// "给 HTTPS 查询塞 A 记录"正是靠这一条拦下的（浏览器会把 A 的 rdata 当 SVCB 解析，
    /// ALPN 变成垃圾，整条解析以 ERR_DNS_NO_MATCHING_SUPPORTED_ALPN 失败）。
    /// </summary>
    public static bool ValidateResponse(Query q, byte[] resp)
    {
        if (q == null || resp == null || resp.Length < 12) return false;
        if (U16(resp, 0) != q.Id) return false;
        var flags = U16(resp, 2);
        if ((flags & 0x8000) == 0) return false;       // 不是应答
        if ((flags & 0x7800) != 0) return false;       // opcode 不是 QUERY
        if (U16(resp, 4) < 1) return false;            // 没有 question
        var rcode = flags & 0x000F;
        if (rcode != 0 && rcode != 3) return false;    // FORMERR/REFUSED/NOTIMP 视作上游不可用

        var p = 12;
        var name = new System.Text.StringBuilder();
        try
        {
            while (true)
            {
                if (p >= resp.Length) return false;
                var l = resp[p]; p++;
                if (l == 0) break;
                if ((l & 0xC0) != 0 || p + l > resp.Length) return false;
                if (name.Length > 0) name.Append('.');
                name.Append(System.Text.Encoding.ASCII.GetString(resp, p, l));
                p += l;
            }
            if (p + 4 > resp.Length) return false;
        }
        catch { return false; }

        if (!string.Equals(name.ToString(), q.Name, StringComparison.OrdinalIgnoreCase)) return false;
        if (U16(resp, p) != q.QType || U16(resp, p + 2) != ClassIn) return false;
        p += 4;

        var an = U16(resp, 6);
        try
        {
            while (an > 0 && p < resp.Length)
            {
                p = SkipName(resp, p, resp.Length);
                if (p + 10 > resp.Length) return false;
                var type = U16(resp, p);
                var rdlen = U16(resp, p + 8);
                p += 10 + rdlen;
                if (p > resp.Length) return false;
                if (type != q.QType && type != TypeCNAME && type != TypeDNAME && type != TypeRRSIG) return false;
                an--;
            }
        }
        catch { return false; }
        return true;
    }

    /// <summary>构造一条 DoH 查询报文（含 EDNS0）。</summary>
    public static byte[] BuildDohQuery(string name, int qtype = TypeA, int udpSize = 1232)
    {
        var labels = name.TrimEnd('.').Split('.', StringSplitOptions.RemoveEmptyEntries);
        var nameLen = 1;
        foreach (var lb in labels)
        {
            if (lb.Length is < 1 or > 63) throw new ArgumentException($"标签长度非法: {lb}");
            nameLen += 1 + lb.Length;
        }

        var outBuf = new byte[12 + nameLen + 4 + 11];
        var p = 0;
        W16(outBuf, p, 0); p += 2;        // ID=0（DoH 推荐）
        W16(outBuf, p, 0x0100); p += 2;   // RD
        W16(outBuf, p, 1); p += 2;        // QDCOUNT
        W16(outBuf, p, 0); p += 2;
        W16(outBuf, p, 0); p += 2;
        W16(outBuf, p, 1); p += 2;        // ARCOUNT（OPT）

        foreach (var lb in labels)
        {
            outBuf[p++] = (byte)lb.Length;
            var bytes = System.Text.Encoding.ASCII.GetBytes(lb);
            Buffer.BlockCopy(bytes, 0, outBuf, p, bytes.Length);
            p += bytes.Length;
        }
        outBuf[p++] = 0;
        W16(outBuf, p, qtype); p += 2;
        W16(outBuf, p, ClassIn); p += 2;

        outBuf[p++] = 0;                  // OPT root name
        W16(outBuf, p, TypeOpt); p += 2;
        W16(outBuf, p, udpSize); p += 2;
        W32(outBuf, p, 0); p += 4;
        W16(outBuf, p, 0); p += 2;

        return outBuf;
    }

    // -------------------------------------------------------- 从应答中取 A 记录

    public static List<string> ParseAAnswers(byte[] msg) => ParseAnswers(msg, TypeA);

    /// <summary>按查询类型解析地址记录：A → 4 字节，AAAA → 16 字节。</summary>
    public static List<string> ParseAnswers(byte[] msg, int qtype = TypeA)
    {
        var result = new List<string>();
        if (msg.Length < 12) return result;
        // 头部布局：ID(0) FLAGS(2) QDCOUNT(4) ANCOUNT(6) NSCOUNT(8) ARCOUNT(10)
        var an = U16(msg, 6);
        if (an == 0) return result;
        if ((U16(msg, 2) & 0x0200) != 0) return result; // TC 位：截断，不可信

        var p = 12;
        var qd = U16(msg, 4);
        while (qd > 0 && p < msg.Length)
        {
            p = SkipName(msg, p, msg.Length);
            p += 4;
            qd--;
        }

        for (var i = 0; i < an && p < msg.Length; i++)
        {
            p = SkipName(msg, p, msg.Length);
            if (p + 10 > msg.Length) break;
            var type = U16(msg, p);
            var rdlen = U16(msg, p + 8);
            var rdata = p + 10;
            if (qtype == TypeA && type == TypeA && rdlen == 4 && rdata + 4 <= msg.Length)
            {
                result.Add($"{msg[rdata]}.{msg[rdata + 1]}.{msg[rdata + 2]}.{msg[rdata + 3]}");
            }
            else if (qtype == TypeAAAA && type == TypeAAAA && rdlen == 16 && rdata + 16 <= msg.Length)
            {
                try
                {
                    var raw = new byte[16];
                    Buffer.BlockCopy(msg, rdata, raw, 0, 16);
                    result.Add(new System.Net.IPAddress(raw).ToString());
                }
                catch { }
            }
            p = rdata + rdlen;
        }
        return result;
    }

    /// <summary>跳过（可能压缩的）域名，返回下一个字段的偏移。</summary>
    public static int SkipName(byte[] b, int start, int end)
    {
        var p = start;
        var guard = 0;
        while (true)
        {
            if (p >= end) throw new DnsFormatException("NAME 越界");
            var l = b[p] & 0xFF;
            if (l == 0) return p + 1;
            if ((l & 0xC0) == 0xC0) return p + 2;
            p += 1 + l;
            if (++guard > 128) throw new DnsFormatException("label 过多");
        }
    }

    // ------------------------------------------------------------------ 工具

    public static int U16(byte[] b, int off) => ((b[off] & 0xFF) << 8) | (b[off + 1] & 0xFF);

    public static void W16(byte[] b, int off, int v)
    {
        b[off] = (byte)((v >> 8) & 0xFF);
        b[off + 1] = (byte)(v & 0xFF);
    }

    public static void W32(byte[] b, int off, uint v)
    {
        b[off] = (byte)((v >> 24) & 0xFF);
        b[off + 1] = (byte)((v >> 16) & 0xFF);
        b[off + 2] = (byte)((v >> 8) & 0xFF);
        b[off + 3] = (byte)(v & 0xFF);
    }

    public static byte[] IpToBytes(string ip)
    {
        if (!System.Net.IPAddress.TryParse(ip, out var addr)) return null;
        var b = addr.GetAddressBytes();
        return b.Length == 4 ? b : null;
    }

    /// <summary>按查询类型转 rdata 字节：A 只接受 IPv4，AAAA 只接受 IPv6。</summary>
    public static byte[] IpToBytes(string ip, int qtype)
    {
        if (qtype == TypeA) return IpToBytes(ip);
        if (qtype != TypeAAAA) return null;
        if (!System.Net.IPAddress.TryParse(ip, out var addr)) return null;
        if (addr.AddressFamily != System.Net.Sockets.AddressFamily.InterNetworkV6) return null;
        var b = addr.GetAddressBytes();
        return b.Length == 16 ? b : null;
    }
}
