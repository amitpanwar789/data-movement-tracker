package main

import (
	"fmt"
	"math/rand/v2"
	"strings"
)

const letters = "ABCDEFGHIJKLMNOPQRSTUVWXYZ"

// makePAN returns a made-up Indian tax number (PAN): five letters, four
// digits, one letter. The fourth letter is the holder type, and only these ten
// exist; the scanner ignores anything else.
func makePAN() string {
	letter := func(from string) byte { return from[rand.IntN(len(from))] }
	return fmt.Sprintf("%c%c%c%c%c%04d%c", letter(letters), letter(letters), letter(letters),
		letter("ABCFGHJLPT"), letter(letters), rand.IntN(10000), letter(letters))
}

// addPANs appends n generated PANs to values, all different from each other
// and from the ones already there.
func addPANs(values []string, n int) []string {
	seen := map[string]bool{}
	for _, v := range values {
		seen[v] = true
	}
	for n > 0 {
		pan := makePAN()
		if seen[pan] {
			continue
		}
		seen[pan] = true
		values = append(values, pan)
		n--
	}
	return values
}

// makeText returns n made-up words, ten in each line.
func makeText(n int) []byte {
	var b strings.Builder
	for i := range n {
		for range 2 + rand.IntN(3) {
			b.WriteByte("bdfgklmnprst"[rand.IntN(12)])
			b.WriteByte("aeiou"[rand.IntN(5)])
		}
		if i%10 == 9 {
			b.WriteByte('\n')
		} else {
			b.WriteByte(' ')
		}
	}
	return []byte(b.String())
}

// toCSV and fromCSV are exact opposites, so an edit that changes nothing gives
// a byte-identical file.
func toCSV(values []string) []byte {
	var b strings.Builder
	b.WriteString("id,pan\n")
	for i, v := range values {
		fmt.Fprintf(&b, "%d,%s\n", i+1, v)
	}
	return []byte(b.String())
}

func fromCSV(content []byte) []string {
	values := []string{}
	_, rows, _ := strings.Cut(string(content), "\n") // skip the heading
	for row := range strings.Lines(rows) {
		_, value, _ := strings.Cut(strings.TrimSuffix(row, "\n"), ",")
		values = append(values, value)
	}
	return values
}
