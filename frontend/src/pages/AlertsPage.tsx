import { Link, useSearchParams } from 'react-router'
import { LIST_LIMIT, useAlerts, usePeople, usePolicies } from '../api/processor'
import type { Alert, Severity } from '../api/types'
import { withParam } from '../ui/params'
import { SEVERITY_TEXT, policyText } from '../ui/text'
import { DecisionBadge, Loaded, Select, SeverityBadge, Time } from '../ui/ui'
import { alertTitle } from './alertText'
import './Alerts.css'

const SEVERITIES = Object.keys(SEVERITY_TEXT) as Severity[]

export function AlertsPage() {
  // The address holds the filters, so a shared link and the Back button restore them.
  const [params, setParams] = useSearchParams()
  const severity = SEVERITIES.find((value) => value === params.get('severity'))
  const person = params.get('person') || undefined
  const alerts = useAlerts({ severity, person })
  const people = usePeople().data ?? []

  const setFilter = (name: string, value: string) => setParams(withParam(name, value), { replace: true })

  // A person from an old link stays selectable even if the list does not have them.
  const names = person && !people.includes(person) ? [...people, person] : people

  return (
    <>
      <h1>Alerts</h1>
      <p className="lead">Each alert is one policy that matched one file or AI prompt. Open it to see where the data came from.</p>
      <div className="filters">
        <Select label="Severity" value={severity ?? ''} onChange={(value) => setFilter('severity', value)}
          options={[{ value: '', label: 'Any severity' }, ...SEVERITIES.map((value) => ({ value, label: SEVERITY_TEXT[value] }))]} />
        <Select label="Person" value={person ?? ''} onChange={(value) => setFilter('person', value)}
          options={[{ value: '', label: 'Anyone' }, ...names.map((name) => ({ value: name, label: name }))]} />
      </div>
      <Loaded query={alerts}>
        {(rows) => {
          if (rows.length > 0) return <AlertTable alerts={rows} isOld={alerts.isPlaceholderData} />
          // While a new filter loads, "rows" is still the answer to the previous one.
          if (alerts.isPlaceholderData) return <p className="muted" role="status">Loading…</p>
          if (severity || person) return <p className="panel">No alerts match these filters. <Link to="/alerts">Show all alerts</Link></p>
          return <p className="panel">No alerts yet. To cause one, copy a sensitive file to a public bucket in the <Link to="/playground">Playground</Link>.</p>
        }}
      </Loaded>
    </>
  )
}

function AlertTable({ alerts, isOld }: { alerts: Alert[]; isOld: boolean }) {
  const policies = usePolicies().data
  return (
    <>
      {alerts.length === LIST_LIMIT && <p className="muted">Only the latest {LIST_LIMIT} alerts are shown. Use the filters to find older ones.</p>}
      <div className="table" aria-busy={isOld}>
        <table className="alerts">
          <thead>
            <tr><th>Severity</th><th>What happened</th><th>File or prompt</th><th>Person</th><th>Action taken</th><th>Time</th></tr>
          </thead>
          <tbody>
            {alerts.map((alert) => {
              const policy = policies?.find(({ id }) => id === alert.policy_id)
              return (
                <tr key={alert.id}>
                  <td><SeverityBadge severity={alert.severity} /></td>
                  <td>
                    <Link to={`/alerts/${alert.id}`}>{alertTitle(alert, policy)}</Link>
                    <div className="muted">{policy ? policyText(policy) : `Policy ${alert.policy_id}`}</div>
                  </td>
                  <td className="alerts-item">{alert.artifact_label}</td>
                  <td className="alerts-person">{alert.person_id}</td>
                  <td><DecisionBadge decision={alert.action_taken} /></td>
                  <td><Time at={alert.created_at} /></td>
                </tr>
              )
            })}
          </tbody>
        </table>
      </div>
    </>
  )
}
