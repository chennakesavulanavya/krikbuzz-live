import { useEffect, useState } from 'react'
import { BrowserRouter, Route, Routes } from 'react-router-dom'
import { getHealth } from './api/client'

function Home() {
  const [health, setHealth] = useState(null)
  const [error, setError] = useState(null)

  useEffect(() => {
    getHealth().then(setHealth).catch((e) => setError(e.message))
  }, [])

  return (
    <main className="mx-auto max-w-3xl p-6">
      <h1 className="text-3xl font-bold">Krikbuzz Live</h1>
      <p className="mt-2 text-slate-600">Live cricket match centre with AI.</p>
      <p role="status" className="mt-6">
        Backend:{' '}
        {error ? `unreachable (${error})` : health ? `${health.status}` : 'checking...'}
      </p>
    </main>
  )
}

export default function App() {
  return (
    <BrowserRouter>
      <Routes>
        <Route path="/" element={<Home />} />
      </Routes>
    </BrowserRouter>
  )
}
