import { useEffect } from 'react'
import { Link, Navigate, NavLink, Route, Routes, useLocation } from 'react-router'
import { ActivityPage } from './pages/ActivityPage'
import { AlertPage } from './pages/AlertPage'
import { AlertsPage } from './pages/AlertsPage'
import { FilePage } from './pages/FilePage'
import { FilesPage } from './pages/FilesPage'
import { PlaygroundPage } from './pages/PlaygroundPage'

const SCREENS = [
  { to: '/alerts', label: 'Alerts' },
  { to: '/activity', label: 'Activity' },
  { to: '/files', label: 'Files' },
  { to: '/playground', label: 'Playground' },
]

export function App() {
  const { pathname } = useLocation()
  useEffect(() => {
    const screen = SCREENS.find(({ to }) => pathname.startsWith(to))
    document.title = screen ? `${screen.label} - Data Movement Tracker` : 'Data Movement Tracker'
  }, [pathname])

  return (
    <>
      <header className="topbar">
        <Link to="/alerts" className="brand">Data Movement Tracker</Link>
        <nav aria-label="Screens">
          {SCREENS.map((screen) => (
            <NavLink key={screen.to} to={screen.to}>{screen.label}</NavLink>
          ))}
        </nav>
      </header>
      <main>
        <Routes>
          <Route path="/" element={<Navigate to="/alerts" replace />} />
          <Route path="/alerts" element={<AlertsPage />} />
          <Route path="/alerts/:id" element={<AlertPage />} />
          <Route path="/activity" element={<ActivityPage />} />
          <Route path="/files" element={<FilesPage />} />
          <Route path="/files/:id" element={<FilePage />} />
          <Route path="/playground" element={<PlaygroundPage />} />
          <Route path="*" element={<NotFound />} />
        </Routes>
      </main>
    </>
  )
}

function NotFound() {
  return (
    <>
      <h1>Page not found</h1>
      <p><Link to="/alerts">Go to alerts</Link></p>
    </>
  )
}
