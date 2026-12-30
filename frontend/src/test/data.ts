// The main story: Rahul copies customers.csv to a public bucket, and Yash pastes part of it into a prompt.
// Typed against the contract, so an API change breaks the tests at compile time.
import type { Alert, AlertDetail, Artifact, Lineage, Policy, TrackedEvent, TrackedFile } from '../api/types'

const at = (minute: number) => `2027-01-04T10:${String(minute).padStart(2, '0')}:00Z`

export const customers: Artifact = {
  id: '00000000-0000-4000-8000-000000000001', kind: 'S3_OBJECT', label: 'prod-data/customers.csv', event_id: 's3:up', person_id: 'xena',
  created_at: at(0), bucket: 'prod-data', bucket_label: 'private', key: 'customers.csv', version_id: 'v1', scan_status: 'SCANNED', scan_reason: null, media_type: null,
  deleted_at: null, findings: [{ data_type: 'IN_PAN', distinct_count: 500 }],
}
export const publicCopy: Artifact = {
  ...customers, id: '00000000-0000-4000-8000-000000000002', label: 'public-site/data.csv', event_id: 's3:copy', person_id: 'rahul',
  created_at: at(5), bucket: 'public-site', bucket_label: 'public', key: 'data.csv',
}
export const prompt: Artifact = {
  ...customers, id: '00000000-0000-4000-8000-000000000003', kind: 'PROMPT', label: 'AI prompt', event_id: 'ai:prompt', person_id: 'yash',
  created_at: at(17), bucket: null, bucket_label: null, key: null, version_id: null, findings: [{ data_type: 'IN_PAN', distinct_count: 40 }],
}

const node = ({ id, kind, label, person_id, created_at }: Artifact) => ({ id, kind, label, person_id, created_at })

export const copyLineage: Lineage = {
  artifact_id: publicCopy.id,
  pending: false,
  nodes: [node(customers), node(publicCopy)],
  edges: [{ parent_id: customers.id, child_id: publicCopy.id, method: 'DIRECT_COPY', confidence: 'CERTAIN', evidence: { copy_source: 'prod-data/customers.csv' } }],
}
export const promptLineage: Lineage = {
  artifact_id: prompt.id,
  pending: false,
  nodes: [node(customers), node(prompt)],
  edges: [{
    parent_id: customers.id, child_id: prompt.id, method: 'PII_OVERLAP', confidence: 'PROBABLE',
    evidence: { read_event_id: 's3:read', read_at: at(5), shared_values: 38, child_values: 40, containment: 0.95 },
  }],
}
/** customers.csv has two children here, so the graph branches. */
export const customersLineage: Lineage = {
  artifact_id: customers.id,
  pending: false,
  nodes: [node(customers), node(publicCopy), node(prompt)],
  edges: [...copyLineage.edges, ...promptLineage.edges],
}

export const copyAlert: Alert = {
  id: '00000000-0000-4000-8000-0000000000a1', policy_id: 'sensitive-file-in-public-bucket', event_id: 's3:copy', artifact_id: publicCopy.id,
  artifact_label: publicCopy.label, person_id: 'rahul', severity: 'CRITICAL', action_taken: 'ALERT', created_at: at(6),
}
export const promptAlert: Alert = {
  id: '00000000-0000-4000-8000-0000000000a2', policy_id: 'pan-in-prompt', event_id: 'ai:prompt', artifact_id: prompt.id,
  artifact_label: prompt.label, person_id: 'yash', severity: 'HIGH', action_taken: 'BLOCK', created_at: at(17),
}
export const promptAlertDetail: AlertDetail = { ...promptAlert, lineage: promptLineage }
export const copyAlertDetail: AlertDetail = { ...copyAlert, lineage: copyLineage }

export const policies: Policy[] = [
  { id: 'pan-in-prompt', source: 'ai_gateway', data_types: ['IN_PAN'], min_count: 5, bucket_label: null, action: 'BLOCK', severity: 'HIGH' },
  { id: 'sensitive-file-in-public-bucket', source: 'aws_s3', data_types: ['AADHAAR', 'CARD', 'IN_PAN'], min_count: 1, bucket_label: 'public', action: 'ALERT', severity: 'CRITICAL' },
]

function s3Event(artifact: Artifact, action: TrackedEvent['action'], source: string | null = null): TrackedEvent {
  return {
    event_id: artifact.event_id, source: 'aws_s3', action, person_id: artifact.person_id, occurred_at: artifact.created_at,
    received_at: artifact.created_at, artifact_id: artifact.id,
    payload: {
      schema_version: 1, event_id: artifact.event_id, source: 'aws_s3', action, occurred_at: artifact.created_at,
      actor: { raw_id: `arn:aws:iam::111122223333:user/${artifact.person_id}` },
      resource: { bucket: artifact.bucket!, key: artifact.key!, version_id: artifact.version_id },
      copy_source: source ? { bucket: 'prod-data', key: source, version_id: null } : null, prompt: null,
    },
  }
}
export const uploadEvent = s3Event(customers, 'OBJECT_UPLOADED')
export const copyEvent = s3Event(publicCopy, 'OBJECT_COPIED', 'customers.csv')
export const readEvent: TrackedEvent = {
  ...s3Event({ ...customers, event_id: 's3:read', person_id: 'yash', created_at: at(5), version_id: null }, 'OBJECT_READ'), artifact_id: null,
}
export const promptEvent: TrackedEvent = {
  event_id: 'ai:prompt', source: 'ai_gateway', action: 'PROMPT_SUBMITTED', person_id: 'yash', occurred_at: at(17), received_at: at(17), artifact_id: prompt.id,
  payload: {
    schema_version: 1, event_id: 'ai:prompt', source: 'ai_gateway', action: 'PROMPT_SUBMITTED', occurred_at: at(17), actor: { raw_id: 'gwkey:yash-laptop' },
    resource: null, copy_source: null,
    prompt: {
      model: 'demo-model', redacted_text: 'Summarise these customers: [IN_PAN]', decision: 'BLOCK', policy_id: 'pan-in-prompt',
      findings: [{ data_type: 'IN_PAN', distinct_count: 40, fingerprints: ['a'.repeat(64)] }],
    },
  },
}

const file = (artifact: Artifact, moved_to: number): TrackedFile => {
  const { id, label, event_id, person_id, created_at, scan_status, scan_reason, media_type, deleted_at, findings } = artifact
  return {
    id, label, event_id, person_id, created_at, scan_status, scan_reason, media_type, deleted_at, findings, bucket: artifact.bucket!, bucket_label: artifact.bucket_label!,
    key: artifact.key!, version_id: artifact.version_id!, versions: 1, moved_to,
  }
}
export const customersFile = file(customers, 2)
export const publicFile = file(publicCopy, 0)
