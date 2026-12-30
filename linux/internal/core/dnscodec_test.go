package core

import (
	"encoding/binary"
	"testing"
)

// buildQuery 造一条查询：id 固定 0x1234，name=github.com，qtype 指定。
func buildQuery(qtype uint16) []byte {
	q := make([]byte, 12)
	binary.BigEndian.PutUint16(q[0:], 0x1234)
	binary.BigEndian.PutUint16(q[2:], 0x0100) // RD
	binary.BigEndian.PutUint16(q[4:], 1)      // QDCOUNT
	for _, l := range []string{"github", "com"} {
		q = append(q, byte(len(l)))
		q = append(q, l...)
	}
	q = append(q, 0)
	q = append(q, byte(qtype>>8), byte(qtype))
	q = append(q, 0, 1) // IN
	return q
}

// buildAnswer 造一条给 query 的应答，answer 里塞 (type, rdata)。
func buildAnswer(q []byte, answers [][2]any) []byte {
	resp := make([]byte, 12)
	copy(resp[0:], q[0:2])
	binary.BigEndian.PutUint16(resp[2:], 0x8180)
	binary.BigEndian.PutUint16(resp[4:], 1)
	binary.BigEndian.PutUint16(resp[6:], uint16(len(answers)))
	resp = append(resp, q[12:]...)
	for _, a := range answers {
		resp = append(resp, 0xC0, 0x0C)
		resp = append(resp, byte(a[0].(uint16)>>8), byte(a[0].(uint16)))
		resp = append(resp, 0, 1)
		resp = append(resp, 0, 0, 0, 60)
		rd := a[1].([]byte)
		resp = append(resp, byte(len(rd)>>8), byte(len(rd)))
		resp = append(resp, rd...)
	}
	return resp
}

// TestValidateResponseRejectsTypeSwap 钉住注入的典型形态：
// 给 HTTPS(65) 查询塞一条 A 记录——浏览器会把 4 字节 rdata 当 SVCB 解析，
// ALPN 变垃圾，整条解析以 ERR_DNS_NO_MATCHING_SUPPORTED_ALPN 失败。
func TestValidateResponseRejectsTypeSwap(t *testing.T) {
	q := buildQuery(TypeHTTPS)
	parsed, err := ParseQuery(q)
	if err != nil {
		t.Fatalf("解析查询失败：%v", err)
	}
	injected := buildAnswer(q, [][2]any{{uint16(TypeA), []byte{20, 205, 243, 166}}})
	if ValidateResponse(parsed, injected) {
		t.Fatal("HTTPS 查询收到 A 记录应答必须判为伪造")
	}
	ok := buildAnswer(q, [][2]any{{uint16(TypeHTTPS), make([]byte, 0)}})
	_ = ok // 空 rdata 的 HTTPS 记录本身也应被接受（类型自洽），但这里不强制要求
}

// TestValidateResponseAcceptsCnameChain 合法 CNAME 链必须放过，否则会把真应答当伪造丢掉。
func TestValidateResponseAcceptsCnameChain(t *testing.T) {
	q := buildQuery(TypeA)
	parsed, err := ParseQuery(q)
	if err != nil {
		t.Fatalf("解析查询失败：%v", err)
	}
	// CNAME 的 rdata 用一个指向 0x0C 的压缩名
	rdata := []byte{0xC0, 0x0C}
	resp := buildAnswer(q, [][2]any{
		{uint16(TypeCNAME), rdata},
		{uint16(TypeA), []byte{20, 205, 243, 166}},
	})
	if !ValidateResponse(parsed, resp) {
		t.Fatal("CNAME + A 的合法应答被误判为伪造")
	}
}

// TestBuildEmptyIsNodata 钉住 SVCB/HTTPS 抑制的应答形态：rcode 0、ANCOUNT 0、question 原样。
func TestBuildEmptyIsNodata(t *testing.T) {
	q := buildQuery(TypeHTTPS)
	parsedQ, err := ParseQuery(q)
	if err != nil {
		t.Fatalf("解析查询失败：%v", err)
	}
	out := BuildEmpty(parsedQ, 0)
	if len(out) < 12 {
		t.Fatal("应答过短")
	}
	if binary.BigEndian.Uint16(out[0:]) != 0x1234 {
		t.Fatal("事务 ID 未回显")
	}
	if binary.BigEndian.Uint16(out[6:]) != 0 {
		t.Fatal("NODATA 的 ANCOUNT 必须为 0")
	}
	if rcode := binary.BigEndian.Uint16(out[2:]) & 0x0F; rcode != 0 {
		t.Fatalf("NODATA 的 rcode 必须为 0，实际 %d", rcode)
	}
}
