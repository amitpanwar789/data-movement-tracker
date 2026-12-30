// The five stories, as data. useScenario.ts runs them and ScenarioView.tsx shows them.
import { HttpError } from '../api/http'
import { type PromptResult, sendPrompt, simulator } from '../api/simulator'
import type { SimObject, Step } from '../api/types'
import type { Prediction } from './rules'

/** What the user can set before a step. A null text means: use the prefilled one. */
export type Inputs = { keep: number; add: number; pasted: number; text: string | null }

/** What a step has to work with. */
export type Context = { folder: string; keep: number; add: number; text: string; results: Result[] }

/** An S3 step gives a log, a prompt gives an answer. A step that no component can see has no event ID. */
export type Result = { eventId: string | null; log?: Step; answer?: PromptResult }

export type StepDef = {
  title: string
  explain: string // one sentence: what will happen
  button: string
  controls?: 'edit' | 'prompt'
  run: (context: Context) => Promise<Result>
  /** What should be linked, if that does not depend on the controls. */
  predicted?: Prediction
  /** This step can give a parent to what an earlier step (by its index) created. */
  relinks?: number
}
export type Scenario = { id: string; title: string; summary: string; steps: StepDef[] }

// Small enough that a slider can hit 9 and 10 exactly.
export const EDIT_FILE_PANS = 100
const FILE_PANS = 500

export const customersFile = (folder: string): SimObject => ({ bucket: 'prod-data', key: `${folder}/customers.csv` })
const policyFile = (folder: string): SimObject => ({ bucket: 'prod-data', key: `${folder}/policy.docx` })
const teamCopy = (folder: string): SimObject => ({ bucket: 'team-data', key: `${folder}/temp.csv` })

const viaS3 = async (request: Promise<Step>): Promise<Result> => {
  const log = await request
  return { eventId: log.event_id, log }
}

const xenaUploads = (count: number): StepDef => ({
  title: 'Xena uploads customers.csv',
  explain: `Puts a file with ${count} generated PANs into the private bucket prod-data.`,
  button: 'Upload the file',
  run: ({ folder }) => viaS3(simulator.upload('xena', customersFile(folder), count)),
})

const yashDownloads: StepDef = {
  title: 'Yash downloads it',
  explain: 'S3 logs who read which file, and that is the only trace a download leaves.',
  button: 'Download the file',
  run: ({ folder }) => viaS3(simulator.read('yash', customersFile(folder))),
}

const yashSendsPrompt: StepDef = {
  title: 'Yash pastes values into an AI prompt',
  explain: 'The gateway scans the prompt before anything reaches the AI provider, and answers at once.',
  button: 'Send the prompt',
  controls: 'prompt',
  run: async ({ text }) => {
    const answer = await sendPrompt('yash', text)
    if (answer.eventId) return { eventId: answer.eventId, answer }
    // Without an ID the gateway did not record it, so this can be tried again.
    if (answer.outcome === 'failed') throw new HttpError(answer.status, { error: answer.message })
    throw new Error('The gateway gave no event ID, so this page cannot follow the prompt.')
  },
}

export const SCENARIOS: Scenario[] = [
  {
    id: 'copy',
    title: 'Copy to a public bucket',
    summary: 'A sensitive file reaches a public bucket through a harmless-looking copy. S3 names the source of every copy, so the path is certain.',
    steps: [
      xenaUploads(FILE_PANS),
      {
        title: 'Rahul copies it to team-data/temp.csv',
        explain: 'The bucket is still private, so this gives a link to the original but no alert.',
        button: 'Copy to team-data',
        run: ({ folder }) => viaS3(simulator.copy('rahul', customersFile(folder), teamCopy(folder))),
      },
      {
        title: 'Rahul copies that to public-site/data.csv',
        explain: 'Now sensitive data is in a public bucket, which should raise a critical alert with the full path back to customers.csv.',
        button: 'Copy to public-site',
        run: ({ folder }) => viaS3(simulator.copy('rahul', teamCopy(folder), { bucket: 'public-site', key: `${folder}/data.csv` })),
      },
    ],
  },
  {
    id: 'edit',
    title: 'Edit on a laptop, then upload',
    summary: 'The file changes where no log can see it. The processor compares the content of both files to find the source again.',
    steps: [
      xenaUploads(EDIT_FILE_PANS),
      yashDownloads,
      {
        title: 'Yash edits the file on a laptop',
        explain: 'The system sees nothing here, because no log exists for what happens on a laptop.',
        button: 'Edit the file',
        run: async () => ({ eventId: null }),
      },
      {
        title: 'Yash uploads report.csv',
        explain: 'Choose what the edit did to the file; the processor will only see the finished report.csv.',
        button: 'Upload report.csv',
        controls: 'edit',
        run: ({ folder, keep, add }) => viaS3(simulator.edit('yash', customersFile(folder), { bucket: 'team-data', key: `${folder}/report.csv` }, keep, add)),
      },
    ],
  },
  {
    id: 'document',
    title: 'Word file, edited and saved as PDF',
    summary: 'The new file has another name, another format and other bytes. Only the text inside both files shows where it came from.',
    steps: [
      {
        title: 'Xena uploads policy.docx',
        explain: 'Puts a Word file with a customer data policy into the private bucket prod-data.',
        button: 'Upload the Word file',
        run: ({ folder }) => viaS3(simulator.uploadSample('xena', policyFile(folder), 'policy.docx')),
      },
      {
        ...yashDownloads,
        run: ({ folder }) => viaS3(simulator.read('yash', policyFile(folder))),
      },
      {
        title: 'Yash edits it and saves it as a PDF',
        explain: 'On the laptop, “Mumbai” becomes “Chennai”, “thirty days” becomes “sixty days”, and a new paragraph is added. No log exists for this.',
        button: 'Edit and save as PDF',
        run: async () => ({ eventId: null }),
      },
      {
        title: 'Yash uploads final.pdf',
        explain: 'The processor takes the text out of the PDF and compares it with the files that Yash downloaded in the last 24 hours.',
        button: 'Upload final.pdf',
        predicted: { link: 'SIMILAR_CONTENT', confidence: 'PROBABLE', reason: 'Most of the text is the same.' },
        run: ({ folder }) => viaS3(simulator.uploadSample('yash', { bucket: 'team-data', key: `${folder}/final.pdf` }, 'policy-edited.pdf')),
      },
    ],
  },
  {
    id: 'prompt',
    title: 'Paste into an AI prompt',
    summary: 'The gateway decides on the prompt alone. The processor then works out which file the values came from.',
    steps: [xenaUploads(FILE_PANS), yashDownloads, yashSendsPrompt],
  },
  {
    id: 'late',
    title: 'The download is reported late',
    summary: 'CloudTrail often reports minutes late, so the prompt arrives before the download that explains it. The link is added afterwards.',
    steps: [
      xenaUploads(FILE_PANS),
      {
        title: 'Yash downloads it, but the log is late',
        explain: 'The download happens now, but the simulator holds its log back, as a slow CloudTrail would.',
        button: 'Download, hold the log back',
        run: ({ folder }) => viaS3(simulator.read('yash', customersFile(folder), true)),
      },
      {
        ...yashSendsPrompt,
        explain: 'The gateway decides without the log, but the processor cannot name a source yet, because it has not heard of the download.',
      },
      {
        title: 'The download log arrives',
        explain: 'The processor checks everything Yash created after that download again, so the missing link can appear now.',
        button: 'Deliver the late download log',
        relinks: 2,
        run: ({ results }) => viaS3(simulator.release(results.find((result) => result.log?.delivered === false)!.eventId!)),
      },
    ],
  },
]
