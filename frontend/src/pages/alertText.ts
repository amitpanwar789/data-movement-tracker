import type { Alert, Decision, Policy } from '../api/types'

export const isPrompt = (alert: Alert) => alert.artifact_label === 'AI prompt' // a file's label is "bucket/key"

/** The alert in plain words. The policy says whether the file's bucket is public; it can be missing. */
export function alertTitle(alert: Alert, policy: Policy | undefined): string {
  if (isPrompt(alert)) return 'Sensitive data in an AI prompt'
  return policy?.bucket_label ? `Sensitive data in a ${policy.bucket_label} bucket` : 'Sensitive data in a file'
}

/** What the action meant for the person who triggered it. */
export function actionMeaning(alert: Alert): string {
  if (!isPrompt(alert)) return 'Nothing was stopped. AWS reports a file action only after it has happened.'
  const meaning: Record<Decision, string> = {
    BLOCK: 'The prompt was not sent to the AI provider.',
    REDACT: 'The prompt was sent with the sensitive values removed.',
    ALERT: 'Nothing was stopped. The prompt was sent as it was.',
    ALLOW: 'Nothing was stopped. The prompt was sent as it was.',
  }
  return meaning[alert.action_taken]
}
