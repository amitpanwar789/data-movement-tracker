// Plain-language names for the backend's codes. Each Record must cover every code, so a new one fails the build.
import type { Action, DataType, Decision, Finding, LineageEdge, Policy, Severity } from '../api/types'

export const ACTION_TEXT: Record<Action, string> = {
  OBJECT_UPLOADED: 'Uploaded',
  OBJECT_READ: 'Downloaded',
  OBJECT_COPIED: 'Copied',
  OBJECT_DELETED: 'Deleted',
  PROMPT_SUBMITTED: 'Sent AI prompt',
}

export const DECISION_TEXT: Record<Decision, string> = {
  ALLOW: 'Allowed',
  ALERT: 'Alert only',
  REDACT: 'Redacted',
  BLOCK: 'Blocked',
}

export const SEVERITY_TEXT: Record<Severity, string> = { CRITICAL: 'Critical', HIGH: 'High', MEDIUM: 'Medium', LOW: 'Low' }

export const CONFIDENCE_TEXT: Record<LineageEdge['confidence'], string> = { CERTAIN: 'Certain', HIGH: 'High', PROBABLE: 'Probable' }

export const METHOD_TEXT: Record<LineageEdge['method'], string> = {
  DIRECT_COPY: 'Copied in S3',
  SAME_CONTENT: 'Same content',
  PII_OVERLAP: 'Matching values',
}

const DATA_TYPE_TEXT: Record<DataType, [one: string, many: string]> = {
  IN_PAN: ['PAN', 'PANs'],
  AADHAAR: ['Aadhaar number', 'Aadhaar numbers'],
  CARD: ['card number', 'card numbers'],
}

export const countText = (count: number, one: string, many = `${one}s`) => `${count.toLocaleString('en')} ${count === 1 ? one : many}`

export const findingText = (finding: Finding) => countText(finding.distinct_count, ...DATA_TYPE_TEXT[finding.data_type])

/** For example "Blocks a prompt with 5 or more PANs". */
export function policyText(policy: Policy): string {
  const types = policy.data_types.map((type) => DATA_TYPE_TEXT[type][1]).join(', ').replace(/, ([^,]*)$/, ' or $1')
  const verb = { ALLOW: 'Allows', ALERT: 'Alerts on', REDACT: 'Redacts', BLOCK: 'Blocks' }[policy.action]
  const what = policy.source === 'ai_gateway' ? 'a prompt' : policy.bucket_label ? `a file in a ${policy.bucket_label} bucket` : 'a file'
  return `${verb} ${what} with ${policy.min_count} or more ${types}`
}

/** "yash" becomes "Yash" in a sentence. An identity that no person was found for, such as an ARN, stays as it is. */
export const personName = (id: string) => (/^[a-z]+$/.test(id) ? id.charAt(0).toUpperCase() + id.slice(1) : id)
