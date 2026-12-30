package core

import (
	"encoding/binary"
	"errors"
	"net"
	"strings"
)

// DNS 常量
const (
	TypeA     = 1
	TypeAAAA  = 28
	TypeCNAME = 5
	TypeOPT   = 41
	TypeDNAME = 39
	TypeRRSIG = 46
	// SVCB / HTTPS：ALPN、ipv4hint、ECH 都挂在这两条记录里。见 ValidateResponse 与
	// run.go 里"本地 NODATA"的注释——明文 53 上被注入的这类应答是
	// ERR_DNS_NO_MATCHING_SUPPORTED_ALPN 的来源。
	TypeSVCB  = 64
	TypeHTTPS = 65
	ClassIN   = 1
)

// RCodeSERVFAIL：上游全部失败（或只收到伪造包）时回给客户端，让它立刻换路而不是干等。
const RCodeSERVFAIL = 2

// 头部各字段的偏移。写死成常量是为了避免"读成另一个字段"这类低级错误：
// 曾出现过把 QDCOUNT(4) 与 ANCOUNT(6) 读反，导致从 DoH 应答里永远取不到 A 记录。
const (
	offID      = 0
	offFlags   = 2
	offQDCount = 4
	offANCount = 6
	offNSCount = 8
	offARCount = 10
	hdrLen     = 12
)

var errMalformed = errors.New("malformed dns message")

// Query 是解析出的客户端查询。QuestionBytes 保留原始 question 区段，
// 回包时原样复制，避免重新编码名字带来的大小写 / 转义差异。
type Query struct {
	ID            uint16
	RD            bool
	Name          string
	QType         uint16
	QuestionBytes []byte
	UDPSize       int
	EDNS          bool
}

// ParseQuery 解析一个查询报文。只支持单 question，允许 EDNS0 OPT。
func ParseQuery(msg []byte) (*Query, error) {
	if len(msg) < hdrLen {
		return nil, errMalformed
	}
	id := binary.BigEndian.Uint16(msg[offID:])
	flags := binary.BigEndian.Uint16(msg[offFlags:])
	if flags&0x8000 != 0 {
		return nil, errors.New("not a query")
	}
	if binary.BigEndian.Uint16(msg[offQDCount:]) != 1 {
		return nil, errors.New("qdcount != 1")
	}

	p := hdrLen
	var sb strings.Builder
	labels := 0
	for {
		if p >= len(msg) {
			return nil, errMalformed
		}
		l := int(msg[p])
		if l == 0 {
			p++
			break
		}
		if l&0xC0 != 0 {
			return nil, errors.New("compressed qname not allowed")
		}
		p++
		if p+l > len(msg) {
			return nil, errMalformed
		}
		if sb.Len() > 0 {
			sb.WriteByte('.')
		}
		sb.Write(msg[p : p+l])
		p += l
		if labels++; labels > 128 {
			return nil, errors.New("too many labels")
		}
	}
	if p+4 > len(msg) {
		return nil, errMalformed
	}
	qtype := binary.BigEndian.Uint16(msg[p:])
	p += 4
	question := append([]byte(nil), msg[hdrLen:p]...)

	// 跳过 an/ns（查询里通常为 0），再在 additional 里找 OPT 取 UDP 载荷上限。
	r := p
	skip := int(binary.BigEndian.Uint16(msg[offANCount:])) + int(binary.BigEndian.Uint16(msg[offNSCount:]))
	for skip > 0 && r < len(msg) {
		var err error
		if r, err = skipName(msg, r); err != nil {
			break
		}
		if r+10 > len(msg) {
			break
		}
		r += 10 + int(binary.BigEndian.Uint16(msg[r+8:]))
		skip--
	}

	udpSize := 512
	edns := false
	additional := int(binary.BigEndian.Uint16(msg[offARCount:]))
	for additional > 0 && r < len(msg) {
		var err error
		if r, err = skipName(msg, r); err != nil {
			break
		}
		if r+10 > len(msg) {
			break
		}
		typ := binary.BigEndian.Uint16(msg[r:])
		klass := int(binary.BigEndian.Uint16(msg[r+2:]))
		rdlen := int(binary.BigEndian.Uint16(msg[r+8:]))
		if typ == TypeOPT && klass > udpSize {
			udpSize = klass
			edns = true
		}
		if typ == TypeOPT {
			edns = true
		}
		r += 10 + rdlen
		additional--
	}

	return &Query{
		ID:            id,
		RD:            flags&0x0100 != 0,
		Name:          strings.TrimSuffix(sb.String(), "."),
		QType:         qtype,
		QuestionBytes: question,
		UDPSize:       udpSize,
		EDNS:          edns,
	}, nil
}

// BuildResponse 构造应答。ips 按 q.QType 分族取用（A 只取 v4、AAAA 只取 v6）；TTL 固定，与内部缓存对齐。
func BuildResponse(q *Query, ips []net.IP, ttl uint32, rcode int) []byte {
	// 按查询类型挑地址：A 只回 v4、AAAA 只回 v6。
	// 早先这里写死成"只处理 TypeA"，所以 AAAA 查询永远 NODATA——
	// 那是"把客户端逼到 IPv4"的刻意选择，现在改成按需给 v6（见 ipv6.go 的注释）。
	var answers []net.IP
	switch q.QType {
	case TypeA:
		for _, ip := range ips {
			if v4 := ip.To4(); v4 != nil {
				answers = append(answers, v4)
			}
		}
	case TypeAAAA:
		for _, ip := range ips {
			if ip.To4() != nil || ip.To16() == nil {
				continue
			}
			answers = append(answers, ip.To16())
		}
	}
	optLen := 0
	if q.EDNS {
		optLen = 11
	}
	out := make([]byte, 0, hdrLen+len(q.QuestionBytes)+len(answers)*16+optLen)

	var h [hdrLen]byte
	binary.BigEndian.PutUint16(h[offID:], q.ID)
	flags := uint16(0x8000) // QR
	if q.RD {
		flags |= 0x0100
	}
	flags |= 0x0080 // RA
	flags |= uint16(rcode) & 0x0F
	binary.BigEndian.PutUint16(h[offFlags:], flags)
	binary.BigEndian.PutUint16(h[offQDCount:], 1)
	binary.BigEndian.PutUint16(h[offANCount:], uint16(len(answers)))
	binary.BigEndian.PutUint16(h[offNSCount:], 0)
	if q.EDNS {
		binary.BigEndian.PutUint16(h[offARCount:], 1)
	}
	out = append(out, h[:]...)
	out = append(out, q.QuestionBytes...)

	for _, ip := range answers {
		out = append(out, 0xC0, 0x0C) // 名字指针 → offset 12
		var rr [14]byte
		binary.BigEndian.PutUint16(rr[0:], q.QType)
		binary.BigEndian.PutUint16(rr[2:], ClassIN)
		binary.BigEndian.PutUint32(rr[4:], ttl)
		binary.BigEndian.PutUint16(rr[8:], uint16(len(ip)))
		out = append(out, rr[:10]...)
		out = append(out, ip...)
	}

	if q.EDNS {
		out = append(out, 0) // root name
		var opt [10]byte
		binary.BigEndian.PutUint16(opt[0:], TypeOPT)
		binary.BigEndian.PutUint16(opt[2:], 1232) // 我们声明的载荷上限
		// ttl = 0（ext-rcode/version/flags 全 0），rdlen = 0
		out = append(out, opt[:]...)
	}
	return out
}

// BuildEmpty 本地"这个类型没有记录"应答（NODATA）：question 原样回显、ANCOUNT=0。
//
// SVCB/HTTPS 查询走这条路：客户端收到 NODATA 会按"该域名没有 HTTPS 记录"处理，继续用我们
// 给的 A/AAAA；转发出去则可能收到伪造包（典型形态：把一条 A 记录塞进 HTTPS 查询的应答），
// 浏览器按 SVCB 解析后 ALPN 变成垃圾，整条解析以 ERR_DNS_NO_MATCHING_SUPPORTED_ALPN 失败。
func BuildEmpty(q *Query, rcode int) []byte { return BuildResponse(q, nil, 0, rcode) }

// ValidateResponse 判断 resp 是不是"对 q 的应答"，而不是路上塞进来的伪造包。
//
// 明文 53 的注入分两层：离路线靠猜事务 ID（ID + question 比对即可挡），在路线能镜像 ID，
// 只能靠区段自洽挡——应答的每条 RR 必须是查询类型本身，或 CNAME/DNAME/RRSIG 这类合法中继。
// "给 HTTPS 查询塞 A 记录"正是靠这一条拦下的。
func ValidateResponse(q *Query, resp []byte) bool {
	if q == nil || len(resp) < hdrLen {
		return false
	}
	if binary.BigEndian.Uint16(resp[offID:]) != q.ID {
		return false
	}
	flags := binary.BigEndian.Uint16(resp[offFlags:])
	if flags&0x8000 == 0 || flags&0x7800 != 0 { // 不是应答 / opcode 不是 QUERY
		return false
	}
	if binary.BigEndian.Uint16(resp[offQDCount:]) < 1 {
		return false
	}
	if rc := int(flags & 0x000F); rc != 0 && rc != 3 { // FORMERR/REFUSED/NOTIMP 视作上游不可用
		return false
	}
	p := hdrLen
	var name strings.Builder
	for {
		if p >= len(resp) {
			return false
		}
		l := int(resp[p])
		p++
		if l == 0 {
			break
		}
		if l&0xC0 != 0 || p+l > len(resp) {
			return false
		}
		if name.Len() > 0 {
			name.WriteByte('.')
		}
		name.Write(resp[p : p+l])
		p += l
	}
	if p+4 > len(resp) {
		return false
	}
	if binary.BigEndian.Uint16(resp[p:]) != q.QType ||
		binary.BigEndian.Uint16(resp[p+2:]) != ClassIN {
		return false
	}
	if !strings.EqualFold(name.String(), q.Name) {
		return false
	}
	p += 4
	an := int(binary.BigEndian.Uint16(resp[offANCount:]))
	for i := 0; i < an; i++ {
		var err error
		if p, err = skipName(resp, p); err != nil {
			return false
		}
		if p+10 > len(resp) {
			return false
		}
		typ := binary.BigEndian.Uint16(resp[p:])
		rdlen := int(binary.BigEndian.Uint16(resp[p+8:]))
		p += 10 + rdlen
		if p > len(resp) {
			return false
		}
		if typ != q.QType && typ != TypeCNAME && typ != TypeDNAME && typ != TypeRRSIG {
			return false
		}
	}
	return true
}

// BuildQuery 构造一条发往 DoH 的查询（带 EDNS0，声明 1232）。
func BuildQuery(name string, qtype uint16, udpSize uint16) []byte {
	labels := strings.Split(strings.Trim(name, "."), ".")
	nameLen := 1
	for _, lb := range labels {
		nameLen += 1 + len(lb)
	}
	out := make([]byte, hdrLen, hdrLen+nameLen+4+11)
	binary.BigEndian.PutUint16(out[offFlags:], 0x0100) // RD
	binary.BigEndian.PutUint16(out[offQDCount:], 1)
	binary.BigEndian.PutUint16(out[offARCount:], 1)

	for _, lb := range labels {
		if len(lb) == 0 || len(lb) > 63 {
			continue
		}
		out = append(out, byte(len(lb)))
		out = append(out, lb...)
	}
	out = append(out, 0)
	var tail [4]byte
	binary.BigEndian.PutUint16(tail[0:], qtype)
	binary.BigEndian.PutUint16(tail[2:], ClassIN)
	out = append(out, tail[:]...)

	out = append(out, 0)
	var opt [10]byte
	binary.BigEndian.PutUint16(opt[0:], TypeOPT)
	binary.BigEndian.PutUint16(opt[2:], udpSize)
	out = append(out, opt[:]...)
	return out
}

// ParseAAnswers 只取 A 记录（保留旧名，供只关心 v4 的调用方使用）。
func ParseAAnswers(msg []byte) []net.IP { return ParseAnswers(msg, TypeA) }

// ParseAnswers 按查询类型取地址记录：A → 4 字节 rdata，AAAA → 16 字节 rdata。
// CNAME 等其它记录一律跳过（名字压缩指针也要正确跨过）。
func ParseAnswers(msg []byte, qtype uint16) []net.IP {
	if len(msg) < hdrLen {
		return nil
	}
	an := int(binary.BigEndian.Uint16(msg[offANCount:]))
	if an <= 0 {
		return nil
	}
	p := hdrLen
	qd := int(binary.BigEndian.Uint16(msg[offQDCount:]))
	for qd > 0 && p < len(msg) {
		var err error
		if p, err = skipName(msg, p); err != nil {
			return nil
		}
		p += 4
		qd--
	}
	out := make([]net.IP, 0, an)
	for i := 0; i < an; i++ {
		var err error
		if p, err = skipName(msg, p); err != nil {
			break
		}
		if p+10 > len(msg) {
			break
		}
		typ := binary.BigEndian.Uint16(msg[p:])
		rdlen := int(binary.BigEndian.Uint16(msg[p+8:]))
		rdata := p + 10
		switch {
		case qtype == TypeA && typ == TypeA && rdlen == 4 && rdata+4 <= len(msg):
			out = append(out, net.IPv4(msg[rdata], msg[rdata+1], msg[rdata+2], msg[rdata+3]))
		case qtype == TypeAAAA && typ == TypeAAAA && rdlen == 16 && rdata+16 <= len(msg):
			ip := make(net.IP, 16)
			copy(ip, msg[rdata:rdata+16])
			out = append(out, ip)
		}
		p = rdata + rdlen
	}
	return out
}

// ParseRCode 读应答的 rcode（不含 EDNS 扩展位，够用）。
func ParseRCode(msg []byte) int {
	if len(msg) < hdrLen {
		return -1
	}
	return int(binary.BigEndian.Uint16(msg[offFlags:]) & 0x0F)
}

// skipName 跳过（可能被压缩的）域名，返回下一个字段偏移。
func skipName(b []byte, start int) (int, error) {
	p := start
	guard := 0
	for {
		if p >= len(b) {
			return 0, errMalformed
		}
		l := int(b[p])
		if l == 0 {
			return p + 1, nil
		}
		if l&0xC0 == 0xC0 {
			return p + 2, nil
		}
		p += 1 + l
		if guard++; guard > 128 {
			return 0, errors.New("too many labels")
		}
	}
}
