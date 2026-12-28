package main

import (
	"crypto/hmac"
	"crypto/sha256"
	"encoding/hex"
	"maps"
	"regexp"
	"slices"
	"strings"
)

// detector finds one data type (docs/HLD.md section 4.4).
type detector struct {
	dataType  string
	pattern   *regexp.Regexp
	normalise func(string) string
	valid     func(string) bool
}

// detectors run in this order, each on the previous one's redacted output, so
// that part of a card number is never reported as an Aadhaar number.
var detectors = []detector{
	{"CARD", regexp.MustCompile(`\b(?:\d{13,19}|\d{4}[ -]\d{4}[ -]\d{4}[ -]\d{4}|\d{4}[ -]\d{6}[ -]\d{5})\b`), digitsOnly, luhnValid},
	{"AADHAAR", regexp.MustCompile(`\b[2-9]\d{3}[ -]?\d{4}[ -]?\d{4}\b`), digitsOnly, verhoeffValid},
	{"IN_PAN", regexp.MustCompile(`\b[A-Za-z]{3}[ABCFGHJLPTabcfghjlpt][A-Za-z]\d{4}[A-Za-z]\b`), strings.ToUpper, func(string) bool { return true }},
}

// detected holds distinct normalised values by data type. They are raw PII and
// must never be logged or published.
type detected map[string]map[string]bool

// scan adds the values found in text to d and returns the redacted text.
func (d detected) scan(text string) string {
	for _, det := range detectors {
		text = d.replace(det, text)
	}
	return text
}

func (d detected) replace(det detector, text string) string {
	var out strings.Builder
	for {
		loc := det.pattern.FindStringIndex(text)
		if loc == nil {
			out.WriteString(text)
			return out.String()
		}
		start, end := loc[0], loc[1]
		value := det.normalise(text[start:end])
		if det.valid(value) {
			if d[det.dataType] == nil {
				d[det.dataType] = map[string]bool{}
			}
			d[det.dataType][value] = true
			out.WriteString(text[:start] + "[" + det.dataType + "]")
		} else {
			// Skip only the first group of digits: in "2024 9999 9999 0019" the
			// real number overlaps the match that failed.
			if i := strings.IndexAny(text[start:end], " -"); i >= 0 {
				end = start + i
			}
			out.WriteString(text[:end])
		}
		text = text[end:]
	}
}

// findings replaces the raw values with counts and fingerprints.
func (d detected) findings(key []byte) []finding {
	findings := []finding{}
	for _, det := range detectors {
		values := slices.Sorted(maps.Keys(d[det.dataType]))
		if len(values) == 0 {
			continue
		}
		f := finding{DataType: det.dataType, DistinctCount: len(values)}
		for _, value := range values {
			f.Fingerprints = append(f.Fingerprints, fingerprint(key, det.dataType, value))
		}
		findings = append(findings, f)
	}
	return findings
}

func fingerprint(key []byte, dataType, value string) string {
	mac := hmac.New(sha256.New, key)
	mac.Write([]byte(dataType + ":" + value))
	return hex.EncodeToString(mac.Sum(nil))
}

func digitsOnly(s string) string {
	return strings.NewReplacer(" ", "", "-", "").Replace(s)
}

// luhnValid doubles every second digit from the right; the digit sum must be a
// multiple of ten.
func luhnValid(digits string) bool {
	sum := 0
	for i := range len(digits) {
		d := int(digits[len(digits)-1-i] - '0')
		if i%2 == 1 {
			d *= 2
			if d > 9 {
				d -= 9
			}
		}
		sum += d
	}
	return sum%10 == 0
}

// The standard Verhoeff tables: multiplication and position permutation.
var (
	verhoeffD = [10][10]byte{
		{0, 1, 2, 3, 4, 5, 6, 7, 8, 9}, {1, 2, 3, 4, 0, 6, 7, 8, 9, 5}, {2, 3, 4, 0, 1, 7, 8, 9, 5, 6}, {3, 4, 0, 1, 2, 8, 9, 5, 6, 7},
		{4, 0, 1, 2, 3, 9, 5, 6, 7, 8}, {5, 9, 8, 7, 6, 0, 4, 3, 2, 1}, {6, 5, 9, 8, 7, 1, 0, 4, 3, 2}, {7, 6, 5, 9, 8, 2, 1, 0, 4, 3},
		{8, 7, 6, 5, 9, 3, 2, 1, 0, 4}, {9, 8, 7, 6, 5, 4, 3, 2, 1, 0},
	}
	verhoeffP = [8][10]byte{
		{0, 1, 2, 3, 4, 5, 6, 7, 8, 9}, {1, 5, 7, 6, 2, 8, 3, 0, 9, 4}, {5, 8, 0, 3, 7, 9, 6, 1, 4, 2}, {8, 9, 1, 6, 0, 4, 3, 5, 2, 7},
		{9, 4, 5, 3, 1, 2, 6, 8, 7, 0}, {4, 2, 8, 6, 5, 7, 3, 9, 0, 1}, {2, 7, 9, 3, 8, 0, 6, 4, 1, 5}, {7, 0, 4, 6, 9, 1, 3, 2, 5, 8},
	}
)

func verhoeffValid(digits string) bool {
	var c byte
	for i := range len(digits) {
		digit := digits[len(digits)-1-i] - '0'
		c = verhoeffD[c][verhoeffP[i%8][digit]]
	}
	return c == 0
}
