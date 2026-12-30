package selftest

import (
	"encoding/binary"
	"fmt"
	"net"
	"time"

	"github.com/greatdiviner/fastgithub/linux/internal/core"
)

// Case 是一条自检。
type Case struct {
	Name string
	Run  func() error
}

// All 返回全部用例。设计原则：全部离线可跑（不依赖网络、不改系统配置），
// 因此可以在 CI 与用户机器上无副作用地验证核心逻辑。
func All() []Case {
	cases := []Case{
		{"DNS：查询编码/解析往返", caseQueryRoundTrip},
		{"DNS：应答构造后能解析出同一组 A 记录", caseAnswerRoundTrip},
		{"DNS：AAAA 查询不混入 A 记录", caseAAAANodata},
		{"DNS：AAAA 应答构造后能解析出同一组 v6 记录", caseAAAAAnswerRoundTrip},
		{"DNS：A 查询不混入 AAAA 记录", caseANoV6},
		{"DNS：跳过名字压缩指针（CNAME 前置）", caseCompressedName},
		{"DNS：EDNS0 OPT 的 UDP 载荷被读到", caseEDNS},
		{"域名族：精确、后缀、未知域名", caseFamilies},
		{"候选池：种子齐备 / 去重 / 上限", casePool},
		{"候选池：按族隔离", casePoolIsolation},
		{"选路：应答按 /24 分组轮转错开", caseDiverseAnswers},
		{"选路：自适应预算只放宽不收紧", caseAdaptiveBudget},
	}
	// 平台相关用例（接管/还原系统解析配置）由 resolv_linux.go 提供：
	// 两端机制不同（Linux 改 resolv.conf，macOS 写 /etc/resolver），
	// 但对外接口一致，所以同步这份文件时不用改 All()。
	return append(cases, platformCases()...)
}

// Run 执行全部用例，返回通过数、失败数。
func Run(verbose bool) (int, int) {
	pass, fail := 0, 0
	for _, c := range All() {
		err := func() (err error) {
			defer func() {
				if r := recover(); r != nil {
					err = fmt.Errorf("panic: %v", r)
				}
			}()
			return c.Run()
		}()
		if err != nil {
			fail++
			fmt.Printf("  FAIL  %s\n        %v\n", c.Name, err)
		} else {
			pass++
			fmt.Printf("  PASS  %s\n", c.Name)
		}
	}
	return pass, fail
}

// ---------------------------------------------------------------- DNS 用例

func caseQueryRoundTrip() error {
	raw := core.BuildQuery("api.github.com", core.TypeA, 1232)
	q, err := core.ParseQuery(raw)
	if err != nil {
		return err
	}
	if q.Name != "api.github.com" {
		return fmt.Errorf("name = %q", q.Name)
	}
	if q.QType != core.TypeA {
		return fmt.Errorf("qtype = %d", q.QType)
	}
	if !q.RD {
		return fmt.Errorf("RD 位丢了")
	}
	return nil
}

func caseAnswerRoundTrip() error {
	q, err := core.ParseQuery(core.BuildQuery("github.com", core.TypeA, 1232))
	if err != nil {
		return err
	}
	ips := []net.IP{net.IPv4(140, 82, 112, 3), net.IPv4(20, 205, 243, 166)}
	resp := core.BuildResponse(q, ips, 60, 0)

	// 回归点：ANCOUNT 在 offset 6、QDCOUNT 在 offset 4。
	// 这两个字段读反过一次，导致"应答里明明有 A 记录却解析不出来"。
	if an := binary.BigEndian.Uint16(resp[6:]); an != 2 {
		return fmt.Errorf("ANCOUNT = %d，期望 2", an)
	}
	if qd := binary.BigEndian.Uint16(resp[4:]); qd != 1 {
		return fmt.Errorf("QDCOUNT = %d，期望 1", qd)
	}
	got := core.ParseAAnswers(resp)
	if len(got) != 2 {
		return fmt.Errorf("解析到 %d 条 A 记录，期望 2", len(got))
	}
	for i := range ips {
		if !got[i].Equal(ips[i]) {
			return fmt.Errorf("第 %d 条 = %v，期望 %v", i, got[i], ips[i])
		}
	}
	return nil
}

// caseAAAAAnswerRoundTrip：给 AAAA 查询塞 v6 地址，应答里必须是 AAAA + 16 字节 rdata，
// 且能被 ParseAnswers(TypeAAAA) 原样读回。这是 v6 通道能被客户端看见的前提。
func caseAAAAAnswerRoundTrip() error {
	want := []net.IP{
		net.ParseIP("2606:50c0:8000::154"),
		net.ParseIP("2001:4860:4860::8888"),
	}
	q, err := core.ParseQuery(core.BuildQuery("github.com", core.TypeAAAA, 1232))
	if err != nil {
		return err
	}
	resp := core.BuildResponse(q, want, 60, 0)
	if an := binary.BigEndian.Uint16(resp[6:]); an != 2 {
		return fmt.Errorf("AAAA 应答 %d 条，期望 2", an)
	}
	got := core.ParseAnswers(resp, core.TypeAAAA)
	if len(got) != len(want) {
		return fmt.Errorf("解析出 %d 条 v6，期望 %d", len(got), len(want))
	}
	for i := range want {
		if !got[i].Equal(want[i]) {
			return fmt.Errorf("第 %d 条 = %s，期望 %s", i, got[i], want[i])
		}
	}
	if v4 := core.ParseAnswers(resp, core.TypeA); len(v4) != 0 {
		return fmt.Errorf("把 v6 应答当成 A 解析出了 %d 条", len(v4))
	}
	return nil
}

// caseANoV6：A 查询只回 v4，绝不把 v6 塞进 A 应答（客户端会把它当 4 字节地址读坏）。
func caseANoV6() error {
	q, err := core.ParseQuery(core.BuildQuery("github.com", core.TypeA, 1232))
	if err != nil {
		return err
	}
	mix := []net.IP{net.ParseIP("2606:50c0:8000::154"), net.IPv4(140, 82, 112, 5)}
	resp := core.BuildResponse(q, mix, 60, 0)
	got := core.ParseAnswers(resp, core.TypeA)
	if len(got) != 1 || !got[0].Equal(net.IPv4(140, 82, 112, 5)) {
		return fmt.Errorf("A 应答 = %v，期望只含 140.82.112.5", got)
	}
	return nil
}

func caseAAAANodata() error {
	q, err := core.ParseQuery(core.BuildQuery("github.com", core.TypeAAAA, 1232))
	if err != nil {
		return err
	}
	resp := core.BuildResponse(q, []net.IP{net.IPv4(1, 2, 3, 4)}, 60, 0)
	if an := binary.BigEndian.Uint16(resp[6:]); an != 0 {
		return fmt.Errorf("AAAA 查询返回了 %d 条答案，期望 0", an)
	}
	if rcode := core.ParseRCode(resp); rcode != 0 {
		return fmt.Errorf("rcode = %d，期望 0（NODATA 不是错误）", rcode)
	}
	return nil
}

func caseCompressedName() error {
	// 手工拼一个应答：question + 一条 CNAME（rdata 是指针）+ 一条 A
	q, err := core.ParseQuery(core.BuildQuery("x.github.com", core.TypeA, 1232))
	if err != nil {
		return err
	}
	base := core.BuildResponse(q, nil, 60, 0)
	// 把 ANCOUNT 改成 2
	binary.BigEndian.PutUint16(base[6:], 2)

	// CNAME 记录：名字指针、type=5、class=1、ttl、rdlen=2、rdata=指针
	cname := []byte{0xC0, 0x0C, 0x00, 0x05, 0x00, 0x01, 0x00, 0x00, 0x00, 0x3C, 0x00, 0x02, 0xC0, 0x10}
	// A 记录：名字指针、type=1、class=1、ttl、rdlen=4、1.2.3.4
	arec := []byte{0xC0, 0x0C, 0x00, 0x01, 0x00, 0x01, 0x00, 0x00, 0x00, 0x3C, 0x00, 0x04, 1, 2, 3, 4}

	msg := append([]byte{}, base[:len(base)-11]...) // 去掉原 EDNS OPT
	msg = append(msg, cname...)
	msg = append(msg, arec...)

	got := core.ParseAAnswers(msg)
	if len(got) != 1 {
		return fmt.Errorf("解析到 %d 条 A 记录，期望 1（CNAME 应被跳过）", len(got))
	}
	if !got[0].Equal(net.IPv4(1, 2, 3, 4)) {
		return fmt.Errorf("A 记录 = %v", got[0])
	}
	return nil
}

func caseEDNS() error {
	raw := core.BuildQuery("github.com", core.TypeA, 1232)
	q, err := core.ParseQuery(raw)
	if err != nil {
		return err
	}
	if !q.EDNS {
		return fmt.Errorf("未识别出 OPT 记录")
	}
	if q.UDPSize != 1232 {
		return fmt.Errorf("UDPSize = %d，期望 1232", q.UDPSize)
	}
	// 不带 OPT 的最小查询：应回落到 512
	minimal := core.BuildQuery("github.com", core.TypeA, 1232)
	q2, err := core.ParseQuery(minimal[:len(minimal)-11])
	if err != nil {
		return err
	}
	if q2.EDNS {
		return fmt.Errorf("无 OPT 却识别为 EDNS")
	}
	if q2.UDPSize != 512 {
		return fmt.Errorf("无 OPT 时 UDPSize = %d，期望 512", q2.UDPSize)
	}
	return nil
}

// ---------------------------------------------------------------- 域名族

func caseFamilies() error {
	cases := map[string]core.Family{
		"github.com":                    core.FamilyWeb,
		"www.github.com":                core.FamilyWeb,
		"api.github.com":                core.FamilyAPI,
		"codeload.github.com":           core.FamilyCodeload,
		"uploads.github.com":            core.FamilyUploads,
		"raw.githubusercontent.com":     core.FamilyRaw,
		"objects.githubusercontent.com": core.FamilyRaw,
		"avatars.githubusercontent.com": core.FamilyRaw,
		"github.githubassets.com":       core.FamilyAssets,
		"foo.github.io":                 core.FamilyPages,
		"example.com":                   "",
		"notgithub.com":                 "",
	}
	for host, want := range cases {
		if got := core.FamilyOf(host); got != want {
			return fmt.Errorf("%s → %q，期望 %q", host, got, want)
		}
	}
	// 大小写与尾点
	if core.FamilyOf("GitHub.COM.") != core.FamilyWeb {
		return fmt.Errorf("大小写/尾点未归一化")
	}
	return nil
}

func casePool() error {
	p := core.NewIpPool()
	fams, total := p.Size()
	if fams != len(core.WarmHosts) && fams < 6 {
		return fmt.Errorf("族数量 = %d", fams)
	}
	if total == 0 {
		return fmt.Errorf("池为空")
	}
	// 去重：重复加入不应增长
	n1 := len(p.Snapshot(core.FamilyWeb))
	p.Add(core.FamilyWeb, p.Snapshot(core.FamilyWeb))
	if n2 := len(p.Snapshot(core.FamilyWeb)); n2 != n1 {
		return fmt.Errorf("重复加入后条目 %d → %d", n1, n2)
	}
	// 上限：灌 200 个
	var many []net.IP
	for i := 0; i < 200; i++ {
		many = append(many, net.IPv4(10, 0, byte(i/256), byte(i%256)))
	}
	p.Add(core.FamilyWeb, many)
	if n := len(p.Snapshot(core.FamilyWeb)); n > 64 {
		return fmt.Errorf("上限失效：%d 条", n)
	}
	return nil
}

func casePoolIsolation() error {
	p := core.NewIpPool()
	web := p.Snapshot(core.FamilyWeb)
	raw := p.Snapshot(core.FamilyRaw)
	if len(web) == 0 || len(raw) == 0 {
		return fmt.Errorf("某族为空")
	}
	for _, w := range web {
		for _, r := range raw {
			if w.Equal(r) {
				return fmt.Errorf("族之间出现了共用 IP %v", w)
			}
		}
	}
	return nil
}

// caseDiverseAnswers：同段地址不能挤在应答前几条（客户端重试要分散到不同 /24）。
func caseDiverseAnswers() error {
	in := []net.IP{
		net.ParseIP("1.1.1.1").To4(), net.ParseIP("1.1.1.2").To4(),
		net.ParseIP("2.2.2.1").To4(), net.ParseIP("3.3.3.1").To4(),
	}
	got := core.DiversifyAnswers(in)
	want := []string{"1.1.1.1", "2.2.2.1", "3.3.3.1", "1.1.1.2"}
	if len(got) != len(want) {
		return fmt.Errorf("长度不符：%d", len(got))
	}
	for i := range want {
		if got[i].String() != want[i] {
			return fmt.Errorf("第 %d 条 = %s，应为 %s", i+1, got[i], want[i])
		}
	}
	return nil
}

// caseAdaptiveBudget：快网保持基准预算，慢网放宽但有上限。
func caseAdaptiveBudget() error {
	base := 900 * time.Millisecond
	if b := core.ProfileAdaptiveBudget(base, 30*time.Millisecond); b != base {
		return fmt.Errorf("快网预算被改成了 %v", b)
	}
	if b := core.ProfileAdaptiveBudget(base, 250*time.Millisecond); b <= base || b > 2500*time.Millisecond {
		return fmt.Errorf("慢网预算越界：%v", b)
	}
	return nil
}
