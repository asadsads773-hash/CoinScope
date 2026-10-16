import axios from 'axios'

const api = axios.create({
  baseURL: '/api',
  timeout: 12000,
  headers: { Accept: 'application/json' },
})

export default api
