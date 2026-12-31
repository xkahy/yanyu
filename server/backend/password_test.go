package main

import (
	"encoding/hex"
	"strconv"
	"strings"
	"testing"
)

func TestPBKDF2KeyVectors(t *testing.T) {
	// PBKDF2-HMAC-SHA256 标准测试向量（password="password", salt="salt", dkLen=32）
	cases := []struct {
		iterations int
		wantHex    string
	}{
		{1, "120fb6cffcf8b32c43e7225256c4f837a86548c92ccc35480805987cb70be17b"},
		{2, "ae4d0c95af6b46d32d0adff928f06dd02a303f8ef3c251dfd6e2d85a95474c43"},
		{4096, "c5e478d59288c841aa530db6845c4c8d962893a001ce4e11a4963873aa98134a"},
	}
	for _, tc := range cases {
		got := hex.EncodeToString(pbkdf2Key([]byte("password"), []byte("salt"), tc.iterations, 32))
		if got != tc.wantHex {
			t.Errorf("iterations=%d: got %s, want %s", tc.iterations, got, tc.wantHex)
		}
	}
}

func TestHashAndVerifyPassword(t *testing.T) {
	h1, err := hashPassword("correct horse battery staple")
	if err != nil {
		t.Fatalf("hashPassword: %v", err)
	}
	parts := strings.Split(h1, "$")
	if len(parts) != 4 || parts[0] != "pbkdf2-sha256" {
		t.Fatalf("unexpected hash format: %q", h1)
	}
	iterations, err := strconv.Atoi(parts[1])
	if err != nil || iterations < 100000 {
		t.Fatalf("iterations = %q, want >= 100000", parts[1])
	}
	if !verifyPassword(h1, "correct horse battery staple") {
		t.Fatal("verifyPassword failed for the correct password")
	}
	if verifyPassword(h1, "correct horse battery stapl") {
		t.Fatal("verifyPassword accepted a wrong password")
	}

	h2, err := hashPassword("correct horse battery staple")
	if err != nil {
		t.Fatalf("hashPassword second: %v", err)
	}
	if h1 == h2 {
		t.Fatal("two hashes of the same password are identical; salt is not random")
	}
	if !verifyPassword(h2, "correct horse battery staple") {
		t.Fatal("verifyPassword failed for the second hash")
	}

	for _, bad := range []string{"", "plain-text", "pbkdf2-sha256$abc$x$y", "pbkdf2-sha256$1$!!$!!", "md5$1$a$b", h1 + "$extra"} {
		if verifyPassword(bad, "correct horse battery staple") {
			t.Errorf("verifyPassword accepted malformed hash %q", bad)
		}
	}
}
