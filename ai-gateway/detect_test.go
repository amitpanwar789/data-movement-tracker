package main

import (
	"encoding/json/v2"
	"maps"
	"os"
	"reflect"
	"slices"
	"testing"
)

func TestContractPIICases(t *testing.T) {
	data, err := os.ReadFile("../contracts/pii-test-cases.json")
	if err != nil {
		t.Fatal(err)
	}
	var file struct {
		FingerprintKey string `json:"fingerprint_key"`
		Fingerprints   []struct {
			DataType    string `json:"data_type"`
			Value       string `json:"value"`
			Fingerprint string `json:"fingerprint"`
		} `json:"fingerprints"`
		Cases []struct {
			Name     string              `json:"name"`
			Text     string              `json:"text"`
			Values   map[string][]string `json:"values"`
			Redacted string              `json:"redacted"`
		} `json:"cases"`
	}
	if err := json.Unmarshal(data, &file); err != nil {
		t.Fatal(err)
	}
	if len(file.Cases) == 0 || len(file.Fingerprints) == 0 {
		t.Fatal("no contract cases found")
	}
	for _, c := range file.Cases {
		t.Run(c.Name, func(t *testing.T) {
			found := detected{}
			if got := found.scan(c.Text); got != c.Redacted {
				t.Errorf("redacted %q, want %q", got, c.Redacted)
			}
			values := map[string][]string{}
			for dataType, set := range found {
				values[dataType] = slices.Sorted(maps.Keys(set))
			}
			if !reflect.DeepEqual(values, c.Values) {
				t.Errorf("values %v, want %v", values, c.Values)
			}
		})
	}
	for _, f := range file.Fingerprints {
		if got := fingerprint([]byte(file.FingerprintKey), f.DataType, f.Value); got != f.Fingerprint {
			t.Errorf("fingerprint of %s = %s, want %s", f.DataType, got, f.Fingerprint)
		}
	}
}

func TestTruncateCountsRunes(t *testing.T) {
	for _, tt := range []struct {
		in    string
		limit int
		want  string
	}{{"", 3, ""}, {"abc", 3, "abc"}, {"abcd", 3, "abc"}, {"₹₹₹₹", 3, "₹₹₹"}, {"a₹😀b", 3, "a₹😀"}} {
		if got := truncate(tt.in, tt.limit); got != tt.want {
			t.Errorf("truncate(%q) = %q, want %q", tt.in, got, tt.want)
		}
	}
}
