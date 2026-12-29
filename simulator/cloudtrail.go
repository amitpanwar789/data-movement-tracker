package main

import (
	"time"
	"uuid"
)

// record is one CloudTrail record, with only the fields that matter here.
type record struct {
	EventVersion      string            `json:"eventVersion"`
	EventID           string            `json:"eventID"`
	EventSource       string            `json:"eventSource"`
	EventName         string            `json:"eventName"`
	EventTime         string            `json:"eventTime"`
	AWSRegion         string            `json:"awsRegion"`
	UserIdentity      userIdentity      `json:"userIdentity"`
	RequestParameters requestParameters `json:"requestParameters"`
	ResponseElements  *responseElements `json:"responseElements"` // null for a read, as in AWS
}

type userIdentity struct {
	Type     string `json:"type"`
	ARN      string `json:"arn"`
	UserName string `json:"userName"`
}

type requestParameters struct {
	BucketName string `json:"bucketName"`
	Key        string `json:"key"`
	CopySource string `json:"x-amz-copy-source,omitzero"`
}

type responseElements struct {
	VersionID string `json:"x-amz-version-id"`
}

// newRecord describes person doing eventName to o at the given time.
func newRecord(eventName, person string, o object, at time.Time) record {
	return record{
		EventVersion: "1.11",
		EventID:      uuid.New().String(),
		EventSource:  "s3.amazonaws.com",
		EventName:    eventName,
		// Real CloudTrail has whole seconds only. We add milliseconds because lineage compares
		// times, and several quick clicks would otherwise share one second.
		EventTime:         at.Format("2006-01-02T15:04:05.000Z07:00"),
		AWSRegion:         "ap-south-1",
		UserIdentity:      userIdentity{Type: "IAMUser", ARN: "arn:aws:iam::111122223333:user/" + person, UserName: person},
		RequestParameters: requestParameters{BucketName: o.Bucket, Key: o.Key},
	}
}
