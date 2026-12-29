// Short names for the types generated from contracts/ by "npm run types".
import type { components as Processor } from './processor.gen'
import type { components as Simulator } from './simulator.gen'

type P = Processor['schemas']
export type Action = P['Action']
export type Alert = P['Alert']
export type AlertDetail = P['AlertDetail']
export type Artifact = P['Artifact']
export type DataType = P['DataType']
export type Decision = P['Decision']
export type Finding = P['Finding']
export type Lineage = P['Lineage']
export type LineageNode = Lineage['nodes'][number]
export type LineageEdge = Lineage['edges'][number]
export type Policy = P['Policy']
export type Severity = P['Severity']
export type TrackedEvent = P['Event'] // "Event" is already a browser type
export type TrackedFile = P['File'] // so is "File"

type S = Simulator['schemas']
export type Person = S['Person']
export type Bucket = S['Bucket']
export type SimObject = S['Object']
export type Step = S['Step']
