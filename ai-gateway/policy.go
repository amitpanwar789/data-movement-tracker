package main

import (
	"bytes"
	"crypto/sha256"
	"crypto/subtle"
	"errors"
	"fmt"
	"io"
	"os"
	"slices"

	"gopkg.in/yaml.v3"
)

const (
	allow  = "ALLOW"
	alert  = "ALERT"
	redact = "REDACT"
	block  = "BLOCK"
)

// strength orders the actions; the strongest matching one wins.
var strength = map[string]int{alert: 1, redact: 2, block: 3}

type policy struct {
	ID       string    `yaml:"id"`
	Source   string    `yaml:"source"`
	When     condition `yaml:"when"`
	Action   string    `yaml:"action"`
	Severity string    `yaml:"severity"`
}

type condition struct {
	DataTypes   []string `yaml:"data_types"`
	MinCount    int      `yaml:"min_count"`
	BucketLabel string   `yaml:"bucket_label"`
}

// loadPolicies checks the whole shared file and returns only the prompt policies.
func loadPolicies(path string) ([]policy, error) {
	var file struct {
		Policies []policy `yaml:"policies"`
	}
	if err := decodeStrict(path, &file); err != nil {
		return nil, fmt.Errorf("%s: %w", path, err)
	}
	if len(file.Policies) == 0 {
		return nil, fmt.Errorf("%s: no policies", path)
	}
	var prompts []policy
	seen := map[string]bool{}
	for i, p := range file.Policies {
		if err := p.validate(); err != nil {
			return nil, fmt.Errorf("%s: policy %d (%q): %w", path, i+1, p.ID, err)
		}
		if seen[p.ID] {
			return nil, fmt.Errorf("%s: duplicate policy id %q", path, p.ID)
		}
		seen[p.ID] = true
		if p.Source == "ai_gateway" {
			prompts = append(prompts, p)
		}
	}
	return prompts, nil
}

func (p policy) validate() error {
	if p.ID == "" {
		return errors.New("id is required")
	}
	if len(p.When.DataTypes) == 0 {
		return errors.New("data_types is required")
	}
	for i, t := range p.When.DataTypes {
		if !slices.ContainsFunc(detectors, func(d detector) bool { return d.dataType == t }) {
			return fmt.Errorf("unknown data type %q", t)
		}
		if slices.Contains(p.When.DataTypes[:i], t) {
			return fmt.Errorf("data type %q is listed twice", t)
		}
	}
	if p.When.MinCount < 1 {
		return errors.New("min_count must be at least 1")
	}
	if !slices.Contains([]string{"LOW", "MEDIUM", "HIGH", "CRITICAL"}, p.Severity) {
		return fmt.Errorf("unknown severity %q", p.Severity)
	}
	switch p.Source {
	case "ai_gateway":
		if strength[p.Action] == 0 {
			return fmt.Errorf("unknown action %q", p.Action)
		}
		if p.When.BucketLabel != "" {
			return errors.New("bucket_label does not apply to prompts")
		}
	case "aws_s3":
		if p.Action != alert {
			return errors.New("S3 policies support only ALERT")
		}
		if !slices.Contains([]string{"", "public", "private"}, p.When.BucketLabel) {
			return fmt.Errorf("unknown bucket_label %q", p.When.BucketLabel)
		}
	default:
		return fmt.Errorf("unknown source %q", p.Source)
	}
	return nil
}

// decide returns the strongest matching action and its policy ID, which is nil
// for ALLOW. If two policies tie, the first in the file wins.
func decide(policies []policy, found detected) (string, *string) {
	action, id := allow, (*string)(nil)
	for _, p := range policies {
		total := 0
		for _, t := range p.When.DataTypes {
			total += len(found[t])
		}
		if total >= p.When.MinCount && strength[p.Action] > strength[action] {
			action, id = p.Action, &p.ID
		}
	}
	return action, id
}

type gatewayKey struct {
	name string
	hash [sha256.Size]byte
}

func loadKeys(path string) ([]gatewayKey, error) {
	var file struct {
		Keys []struct {
			Name string `yaml:"name"`
			Key  string `yaml:"key"`
		} `yaml:"keys"`
	}
	if decodeStrict(path, &file) != nil {
		// YAML errors quote values, and here a value may be a secret key.
		return nil, fmt.Errorf("%s: cannot be read, or is not a valid key file", path)
	}
	var keys []gatewayKey
	for i, k := range file.Keys {
		hash := sha256.Sum256([]byte(k.Key))
		repeated := slices.ContainsFunc(keys, func(other gatewayKey) bool { return other.name == k.Name || other.hash == hash })
		if k.Name == "" || k.Key == "" || repeated {
			return nil, fmt.Errorf("%s: key %d is incomplete or repeated", path, i+1)
		}
		keys = append(keys, gatewayKey{k.Name, hash})
	}
	if len(keys) == 0 {
		return nil, fmt.Errorf("%s: no keys", path)
	}
	return keys, nil
}

// findKey returns the name of the key, or "" if it is unknown. Comparing
// equal-length hashes and never stopping early keeps the time constant.
func findKey(keys []gatewayKey, secret string) string {
	hash := sha256.Sum256([]byte(secret))
	name := ""
	for _, k := range keys {
		if subtle.ConstantTimeCompare(k.hash[:], hash[:]) == 1 {
			name = k.name
		}
	}
	return name
}

func decodeStrict(path string, out any) error {
	data, err := os.ReadFile(path)
	if err != nil {
		return err
	}
	dec := yaml.NewDecoder(bytes.NewReader(data))
	dec.KnownFields(true)
	if err := dec.Decode(out); err != nil {
		return err
	}
	// Decode reads one document; settings after a "---" would be lost silently.
	if err := dec.Decode(&yaml.Node{}); err != io.EOF {
		return errors.New("the file must hold exactly one YAML document")
	}
	return nil
}
