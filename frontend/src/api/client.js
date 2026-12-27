import axios from 'axios'

// All REST calls go through this instance. Base URL is same-origin (/api) in dev via the Vite proxy.
export const api = axios.create({ baseURL: import.meta.env.VITE_API_BASE_URL || '/api' })

export const getHealth = () => api.get('/health').then((r) => r.data)
