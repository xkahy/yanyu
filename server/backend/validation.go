package main

import (
	"errors"
	"net/netip"
	"regexp"
	"strings"
	"unicode/utf8"
)

var (
	usernameRe = regexp.MustCompile(`^[a-z0-9_]{3,20}$`)
	aliasRe    = regexp.MustCompile(`^[a-z0-9_-]{2,32}$`)
	emailRe    = regexp.MustCompile(`^[^\s@]+@[^\s@]+\.[^\s@]+$`)
	deviceIDRe = regexp.MustCompile(`^[A-Za-z0-9_.:-]{1,128}$`)
)

// reservedUsernames：与路由前缀/超管后台冲突的用户名。
var reservedUsernames = map[string]bool{
	"api":   true,
	"admin": true, // 超管后台静态路由 /admin/ 占用
}

// reservedAliases：与 /<username>/admin 管理后台路由冲突的别名。
var reservedAliases = map[string]bool{
	"admin": true,
}

const (
	maxNoteRunes  = 200
	maxNameRunes  = 64
	maxEmailLen   = 254
	passwordMin   = 8
	passwordMax   = 64
	usernameMin   = 3
	usernameMax   = 20
	aliasMin      = 2
	aliasMax      = 32
	maxSecretSize = 512
)

func validEmail(s string) bool {
	return len(s) <= maxEmailLen && emailRe.MatchString(s)
}

func validPassword(s string) bool {
	n := utf8.RuneCountInString(s)
	return n >= passwordMin && n <= passwordMax
}

func hasControl(s string) bool {
	for _, r := range s {
		if r < 0x20 || r == 0x7f {
			return true
		}
	}
	return false
}

// normalizeSpec 校验并规范化 IP / CIDR：
//   - 纯 IP 去掉 IPv4-mapped 前缀后输出标准写法；
//   - CIDR 输出掩码后的网络地址（如 203.0.113.50/24 → 203.0.113.0/24）。
func normalizeSpec(raw string) (string, error) {
	s := strings.TrimSpace(raw)
	if s == "" {
		return "", errors.New("IP/CIDR 不能为空")
	}
	if strings.Contains(s, "/") {
		p, err := netip.ParsePrefix(s)
		if err != nil || p.Addr().Zone() != "" {
			return "", errors.New("IP/CIDR 格式不正确")
		}
		if p.Addr().Is4In6() && p.Bits() >= 96 {
			p = netip.PrefixFrom(p.Addr().Unmap(), p.Bits()-96)
		}
		if !p.IsValid() {
			return "", errors.New("IP/CIDR 格式不正确")
		}
		return p.Masked().String(), nil
	}
	a, err := netip.ParseAddr(s)
	if err != nil || a.Zone() != "" {
		return "", errors.New("IP/CIDR 格式不正确")
	}
	return a.Unmap().String(), nil
}

// specMatches 判断一个已规范化的 IP 是否命中白名单条目（IP 或 CIDR）。
func specMatches(spec string, ip netip.Addr) bool {
	if strings.Contains(spec, "/") {
		p, err := netip.ParsePrefix(spec)
		if err != nil {
			return false
		}
		if p.Addr().Is4In6() && p.Bits() >= 96 {
			p = netip.PrefixFrom(p.Addr().Unmap(), p.Bits()-96)
		}
		return p.IsValid() && p.Contains(ip)
	}
	a, err := netip.ParseAddr(spec)
	if err != nil {
		return false
	}
	return a.Unmap() == ip
}
