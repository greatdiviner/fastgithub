package core

import (
	"context"
	"fmt"
	"net/http"
)

// newJSONRequest 构造一个带合适 User-Agent 的 GET 请求。
// GitHub 的 /meta 与 DoH 端点都拒绝空 UA 的请求（403/400）。
func newJSONRequest(ctx context.Context, url string) (*http.Request, error) {
	req, err := http.NewRequestWithContext(ctx, http.MethodGet, url, nil)
	if err != nil {
		return nil, err
	}
	req.Header.Set("User-Agent", "FastGithub-Linux/1.0 (+https://github.com/greatdiviner/fastgithub)")
	req.Header.Set("Accept", "application/json")
	return req, nil
}

func errBadMeta(code int) error {
	return fmt.Errorf("api.github.com/meta: http %d", code)
}
