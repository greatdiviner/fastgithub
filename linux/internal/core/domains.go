package core

import "strings"

// Family 是域名族。候选池、缓存、拉黑表全部按族隔离：
// 同族域名共享一批边缘，跨族复用是"假边缘"的主要来源。
type Family string

const (
	FamilyWeb      Family = "WEB"
	FamilyAPI      Family = "API"
	FamilyCodeload Family = "CODELOAD"
	FamilyUploads  Family = "UPLOADS"
	FamilyRaw      Family = "RAW"
	FamilyAssets   Family = "ASSETS"
	FamilyPages    Family = "PAGES"
)

// AllFamilies 全部族。跨族借用候选时用来遍历"其它族"的地址池。
var AllFamilies = []Family{
	FamilyWeb, FamilyAPI, FamilyCodeload, FamilyUploads,
	FamilyRaw, FamilyAssets, FamilyPages,
}

// Verdict 是族级 HTTP 校验的结果判定。
type Verdict int

const (
	// VerdictReject 明确不是该族的正确边缘（如 codeload 回 404/301）。
	VerdictReject Verdict = iota
	// VerdictAccept 状态码在白名单内。
	VerdictAccept
	// VerdictDegraded 读不到状态行 / 超时 / 非 HTTP 应答：不否决，只是不给加分。
	VerdictDegraded
	// VerdictThrottled 对端明确在限流/封禁我们（429 / 403 / 503 / 风控页）。
	// 这和"IP 坏了"是两件事：被限流时拉黑毫无用处（整族会一起被限），
	// 正确动作是把探测压力降下来、并保住上一轮已坐实的结论。
	VerdictThrottled
)

// Rule 描述某族"三段式探测"的第三段怎么做。
//
// 只做 TCP + TLS 是不够的：存在"TCP 通、TLS 也能握手，但返回 301/404"的假边缘
// （CDN 回源错误、错误的 anycast 节点）。仅看握手时延会把这种 IP 选成最快，
// 用户就拿不到正确内容。
type Rule struct {
	// Method / Path / Body 决定探测请求形状；Path 为空表示不做 HTTP 校验。
	Method string
	Path   string
	Body   string
	Host   string // 空表示用被探测的域名
	// Range 是请求带的 Range 头，用于"只下前几 KB"；空表示不带。
	Range string
	// Needles 是响应体必须命中的内容指纹（大小写不敏感）。
	// 为空表示该族没有可比对的内容：状态行通过即视为坐实。
	Needles []string
	// Classify 把状态码映射成 Verdict。
	Classify func(status int) Verdict
}

func (r Rule) SkipHTTP() bool { return r.Path == "" }

// Rules 是各族的校验规则。与 Windows / Android 版保持完全一致，
// 三端同一套判定标准，便于同一份文档解释。
var Rules = map[Family]Rule{
	FamilyWeb: {
		// 首页只取前 2KB：既拿到首字节内容，又不会变成"下载整个首页"。
		Method: "GET", Path: "/", Range: "bytes=0-2047",
		Needles: []string{"<!DOCTYPE", "<html"},
		Classify: func(code int) Verdict {
			switch {
			case code == 429 || code == 403 || code == 503:
				return VerdictThrottled
			case code >= 200 && code < 400:
				return VerdictAccept
			default:
				return VerdictReject
			}
		},
	},
	FamilyAPI: {
		// /rate_limit 是 GitHub 官方唯一"不计入速率限制配额"的端点（未认证配额只有
		// 60 次/小时，探测打在 /meta 上几分钟就会被 403 干净，表现是 API 族莫名 0 可用）。
		Method: "GET", Path: "/rate_limit",
		Needles: []string{"\"resources\""},
		Classify: func(code int) Verdict {
			switch {
			case code == 200:
				return VerdictAccept
			case code == 429 || code == 403 || code == 503:
				// 匿名配额只有 60 次/小时，共享出口（公司/校园/大 NAT 的 WiFi）上几分钟就能撞到 403。
				return VerdictThrottled
			default:
				return VerdictReject
			}
		},
	},
	FamilyCodeload: {
		// HEAD 一个必定存在的小仓库 zip，仅 200 / 429 算通过：
		// codeload 对不存在的路径会返回 404，对错误边缘常返回 301 回源。
		Method: "HEAD", Path: "/octocat/Hello-World/zip/refs/heads/master",
		Classify: func(code int) Verdict {
			switch {
			case code == 200:
				return VerdictAccept
			case code == 429 || code == 403 || code == 503:
				return VerdictThrottled
			default:
				return VerdictReject
			}
		},
	},
	FamilyUploads: {
		// uploads 只有 POST 才有意义；空 body 的 POST 会被拒（4xx），
		// 但能区分"这是 uploads 服务"与"这是别的站点的边缘"：301/5xx 一律否决。
		Method: "POST", Path: "/", Body: "",
		Classify: func(code int) Verdict {
			switch {
			case code == 301 || code == 302:
				return VerdictReject
			case code == 429 || code == 403:
				return VerdictThrottled
			case code >= 500:
				return VerdictReject
			default:
				return VerdictAccept
			}
		},
	},
	// RAW / ASSETS / PAGES 的多个边缘对任意路径都可能 404，做 HTTP 校验会误杀，只验 TLS。
	FamilyRaw:    {},
	FamilyAssets: {},
	FamilyPages:  {},
}

// 各族的匹配规则：后缀匹配（含子域）。
var familySuffixes = []struct {
	suffix string
	family Family
}{
	{"github.com", FamilyWeb},
	{"githubusercontent.com", FamilyRaw},
	{"githubassets.com", FamilyAssets},
	{"github.io", FamilyPages},
}

// 精确 / 前缀特例：这些必须比后缀规则先命中。
var familyExact = map[string]Family{
	"api.github.com":                FamilyAPI,
	"codeload.github.com":           FamilyCodeload,
	"uploads.github.com":            FamilyUploads,
	"raw.githubusercontent.com":     FamilyRaw,
	"objects.githubusercontent.com": FamilyRaw,
	"gist.githubusercontent.com":    FamilyRaw,
	"avatars.githubusercontent.com": FamilyRaw,
	"media.githubusercontent.com":   FamilyRaw,
	"camo.githubusercontent.com":    FamilyRaw,
}

// FamilyOf 返回域名所属族；不属于任何族返回空串。
func FamilyOf(host string) Family {
	h := strings.ToLower(strings.TrimSuffix(host, "."))
	if f, ok := familyExact[h]; ok {
		return f
	}
	// *.githubusercontent.com 等后缀族的子域
	for _, r := range familySuffixes {
		if h == r.suffix || strings.HasSuffix(h, "."+r.suffix) {
			// 主域 github.com 本身属于 WEB；api/codeload/uploads 已在 exact 里
			return r.family
		}
	}
	return ""
}

// WarmHosts 是预热集合：覆盖用户最常打的 6 个入口。
// 预热让真实查询几乎总是命中缓存，用户感知是"秒开"。
var WarmHosts = []string{
	"github.com",
	"api.github.com",
	"codeload.github.com",
	"raw.githubusercontent.com",
	"github.githubassets.com",
	"objects.githubusercontent.com",
}
