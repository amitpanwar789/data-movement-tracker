package main

import (
	"os"
	"path/filepath"
	"strings"
	"testing"
)

func writeFile(t *testing.T, content string) string {
	t.Helper()
	path := filepath.Join(t.TempDir(), "config.yaml")
	if err := os.WriteFile(path, []byte(content), 0o600); err != nil {
		t.Fatal(err)
	}
	return path
}

func TestSharedConfigFilesLoad(t *testing.T) {
	policies, err := loadPolicies("../config/policies.yaml")
	if err != nil {
		t.Fatal(err)
	}
	if len(policies) != 1 || policies[0].ID != "pan-in-prompt" {
		t.Errorf("prompt policies = %+v, want only pan-in-prompt", policies)
	}
	keys, err := loadKeys("../config/gateway-keys.yaml")
	if err != nil {
		t.Fatal(err)
	}
	if got := findKey(keys, "demo-key-yash"); got != "yash-laptop" {
		t.Errorf("demo-key-yash belongs to %q", got)
	}
	if got := findKey(keys, ""); got != "" {
		t.Errorf("an empty key was accepted as %q", got)
	}
}

func TestInvalidPoliciesAreRejected(t *testing.T) {
	const prompt = "policies:\n  - {id: a, source: ai_gateway, when: {data_types: [IN_PAN], min_count: 1}, action: BLOCK, severity: HIGH}\n"
	const s3 = "policies:\n  - {id: a, source: aws_s3, when: {data_types: [CARD], min_count: 1, bucket_label: public}, action: ALERT, severity: HIGH}\n"
	for _, valid := range []string{prompt, s3} {
		if _, err := loadPolicies(writeFile(t, valid)); err != nil {
			t.Fatalf("valid file rejected: %v", err)
		}
	}
	tests := []struct{ name, base, old, new string }{
		{"empty file", prompt, prompt, ""},
		{"no policies", prompt, prompt, "policies: []"},
		{"unknown key", prompt, "severity:", "colour: red, severity:"},
		{"unknown condition", prompt, "min_count: 1", "min_count: 1, max_count: 2"},
		{"no id", prompt, "id: a", `id: ""`},
		{"unknown source", prompt, "ai_gateway", "email"},
		{"unknown data type", prompt, "IN_PAN", "PASSPORT"},
		{"repeated data type", prompt, "[IN_PAN]", "[IN_PAN, IN_PAN]"},
		{"no data types", prompt, "[IN_PAN]", "[]"},
		{"zero min_count", prompt, "min_count: 1", "min_count: 0"},
		{"unknown action", prompt, "BLOCK", "DROP"},
		{"ALLOW is not an action", prompt, "BLOCK", "ALLOW"},
		{"unknown severity", prompt, "HIGH", "SEVERE"},
		{"bucket label on a prompt", prompt, "min_count: 1", "min_count: 1, bucket_label: public"},
		{"S3 policy cannot block", s3, "ALERT", "BLOCK"},
		{"unknown bucket label", s3, "public", "secret"},
		{"second document", prompt, "HIGH}\n", "HIGH}\n---\npolicies: []\n"},
		{"duplicate id", prompt, prompt, prompt + strings.TrimPrefix(prompt, "policies:\n")},
	}
	for _, tt := range tests {
		t.Run(tt.name, func(t *testing.T) {
			if _, err := loadPolicies(writeFile(t, strings.Replace(tt.base, tt.old, tt.new, 1))); err == nil {
				t.Error("the file was accepted")
			}
		})
	}
	if _, err := loadPolicies("does-not-exist.yaml"); err == nil {
		t.Error("a missing file was accepted")
	}
}

func TestInvalidKeyFilesAreRejectedWithoutLeakingKeys(t *testing.T) {
	for name, content := range map[string]string{
		"empty":          "",
		"no keys":        "keys: []",
		"no name":        "keys: [{key: s3cret}]",
		"no key":         "keys: [{name: a}]",
		"duplicate name": "keys: [{name: a, key: s3cret}, {name: a, key: other}]",
		"duplicate key":  "keys: [{name: a, key: s3cret}, {name: b, key: s3cret}]",
		"unknown field":  "keys: [{name: a, key: s3cret, admin: true}]",
		"wrong shape":    "keys: s3cret",
	} {
		_, err := loadKeys(writeFile(t, content))
		if err == nil {
			t.Errorf("%s: accepted", name)
		} else if strings.Contains(err.Error(), "s3cret") {
			t.Errorf("%s: the error leaks a key: %v", name, err)
		}
	}
}

func TestDecide(t *testing.T) {
	rule := func(id, action string, min int, types ...string) policy {
		return policy{ID: id, Action: action, When: condition{DataTypes: types, MinCount: min}}
	}
	policies := []policy{
		rule("alert-any", alert, 1, "IN_PAN", "CARD", "AADHAAR"),
		rule("redact-card", redact, 1, "CARD"),
		rule("block-many", block, 3, "IN_PAN", "CARD"),
		rule("block-many-too", block, 3, "IN_PAN", "CARD"),
	}
	values := func(n int) map[string]bool {
		set := map[string]bool{}
		for i := range n {
			set[string(rune('a'+i))] = true
		}
		return set
	}
	tests := []struct {
		name       string
		found      detected
		action, id string
	}{
		{"nothing found", detected{}, allow, ""},
		{"alert", detected{"AADHAAR": values(9)}, alert, "alert-any"},
		{"redact beats alert", detected{"CARD": values(1)}, redact, "redact-card"},
		{"just below min_count", detected{"IN_PAN": values(2)}, alert, "alert-any"},
		{"block beats all, counts add up across types, first tie wins", detected{"CARD": values(1), "IN_PAN": values(2)}, block, "block-many"},
	}
	for _, tt := range tests {
		t.Run(tt.name, func(t *testing.T) {
			action, id := decide(policies, tt.found)
			got := ""
			if id != nil {
				got = *id
			}
			if action != tt.action || got != tt.id {
				t.Errorf("got %s %q, want %s %q", action, got, tt.action, tt.id)
			}
		})
	}
}

func TestLoadConfig(t *testing.T) {
	load := func(env map[string]string) (config, error) {
		return loadConfig(func(k string) string { return env[k] })
	}
	cfg, err := load(map[string]string{"FINGERPRINT_KEY": "k", "UPSTREAM_BASE_URL": "https://ai.example/"})
	if err != nil {
		t.Fatal(err)
	}
	if cfg.upstreamURL != "https://ai.example" || cfg.listenAddr != ":8081" || cfg.topic != "activity.v1" {
		t.Errorf("unexpected config: %+v", cfg)
	}
	if _, err := load(nil); err == nil {
		t.Error("a missing FINGERPRINT_KEY was accepted")
	}
	if _, err := load(map[string]string{"FINGERPRINT_KEY": "k", "UPSTREAM_BASE_URL": "fake-ai:8082"}); err == nil {
		t.Error("an upstream without a scheme was accepted")
	}
}
