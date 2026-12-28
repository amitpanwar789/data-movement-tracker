package main

import (
	"encoding/json/jsontext"
	"encoding/json/v2"
	"errors"
	"math"
	"slices"
	"strings"
)

// chatRequest lists every field the gateway accepts. The provider is sent this
// struct re-encoded, so it can never receive anything that was not scanned.
type chatRequest struct {
	Model               string    `json:"model"`
	Messages            []message `json:"messages"`
	Temperature         *float64  `json:"temperature,omitzero"`
	TopP                *float64  `json:"top_p,omitzero"`
	MaxTokens           *int64    `json:"max_tokens,omitzero"`
	MaxCompletionTokens *int64    `json:"max_completion_tokens,omitzero"`
	N                   *int64    `json:"n,omitzero"`
	Seed                *int64    `json:"seed,omitzero"`
	Stream              bool      `json:"stream,omitzero"`
}

type message struct {
	Role    string   `json:"role"`
	Content *content `json:"content"` // nil if missing or null
}

// content is either a plain string or, if parts is not nil, a list of text parts.
type content struct {
	text  string
	parts []textPart
}

type textPart struct {
	Type string `json:"type"`
	Text string `json:"text"`
}

func (c *content) UnmarshalJSONFrom(dec *jsontext.Decoder) error {
	switch dec.PeekKind() {
	case '"':
		return json.UnmarshalDecode(dec, &c.text)
	case '[':
		return json.UnmarshalDecode(dec, &c.parts)
	default:
		return errors.New("content must be a string or an array")
	}
}

func (c content) MarshalJSONTo(enc *jsontext.Encoder) error {
	if c.parts != nil {
		return json.MarshalEncode(enc, c.parts)
	}
	return json.MarshalEncode(enc, c.text)
}

var roles = []string{"system", "developer", "user", "assistant"}

// parseChatRequest rejects anything it does not fully understand. Its errors
// never quote the request, because they are shown to the caller and may be logged.
func parseChatRequest(body []byte) (*chatRequest, error) {
	var req chatRequest
	// json/v2 also rejects duplicate field names, wrong-case names and invalid
	// UTF-8, which another JSON parser could read differently than we do.
	if err := json.Unmarshal(body, &req, json.RejectUnknownMembers(true)); err != nil {
		return nil, errors.New("the body is not valid JSON, or has a field or content type that is not supported")
	}
	inModel := detected{}
	inModel.scan(req.Model)
	switch {
	case req.Stream:
		return nil, errors.New("streaming is not supported")
	case req.Model == "":
		return nil, errors.New("model is required")
	case len(inModel) > 0:
		// The model name is published and forwarded as is, so it must not carry data.
		return nil, errors.New("model is not a valid model name")
	case len(req.Messages) == 0:
		return nil, errors.New("messages must not be empty")
	}
	for _, m := range req.Messages {
		if !slices.Contains(roles, m.Role) {
			return nil, errors.New("message role must be system, developer, user or assistant")
		}
		if m.Content == nil || (m.Content.parts != nil && len(m.Content.parts) == 0) {
			return nil, errors.New("every message needs content")
		}
		for _, p := range m.Content.parts {
			if p.Type != "text" {
				return nil, errors.New("only text content is supported")
			}
		}
	}
	// Numbers are not scanned, so keep them too short to hold a card or Aadhaar number.
	for _, limit := range []*int64{req.MaxTokens, req.MaxCompletionTokens, req.N, req.Seed} {
		if limit != nil && (*limit < math.MinInt32 || *limit > math.MaxInt32) {
			return nil, errors.New("a number is out of range")
		}
	}
	for _, setting := range []*float64{req.Temperature, req.TopP} {
		if setting == nil {
			continue
		}
		if *setting < 0 || *setting > 2 {
			return nil, errors.New("temperature and top_p must be between 0 and 2")
		}
		*setting = math.Round(*setting*1000) / 1000
	}
	// Postgres cannot store NUL, so such a prompt could never be recorded.
	if strings.ContainsRune(req.Model, 0) || slices.ContainsFunc(req.texts(), func(s *string) bool { return strings.ContainsRune(*s, 0) }) {
		return nil, errors.New("text must not contain NUL characters")
	}
	return &req, nil
}

// texts returns pointers to every text in the request, so that callers can
// both scan and redact them.
func (r *chatRequest) texts() []*string {
	var texts []*string
	for i := range r.Messages {
		c := r.Messages[i].Content
		if c.parts == nil {
			texts = append(texts, &c.text)
		}
		for j := range c.parts {
			texts = append(texts, &c.parts[j].Text)
		}
	}
	return texts
}
