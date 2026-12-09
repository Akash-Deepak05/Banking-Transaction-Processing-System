const API_BASE = import.meta.env.VITE_API_URL || '/api';

async function request(path, options = {}) {
  const res = await fetch(`${API_BASE}${path}`, {
    headers: { 'Content-Type': 'application/json', ...(options.headers || {}) },
    ...options,
  });
  const data = await res.json().catch(() => ({}));
  if (!res.ok) {
    const err = new Error(data.message || `Request failed (${res.status})`);
    err.status = res.status;
    err.payload = data;
    throw err;
  }
  return data;
}

export const bankingApi = {
  health: () => request('/health'),
  listAccounts: () => request('/accounts'),
  listCustomers: () => request('/customers'),
  listTransactions: (limit = 50) => request(`/transactions?limit=${limit}`),

  deposit: (payload) =>
    request('/transactions/deposit', { method: 'POST', body: JSON.stringify(payload) }),
  withdraw: (payload) =>
    request('/transactions/withdraw', { method: 'POST', body: JSON.stringify(payload) }),
  transfer: (payload) =>
    request('/transactions/transfer', { method: 'POST', body: JSON.stringify(payload) }),

  runConcurrencySimulation: () =>
    request('/simulations/concurrency', { method: 'POST', body: '{}' }),
  runIdempotencySimulation: (payload) =>
    request('/simulations/idempotency', { method: 'POST', body: JSON.stringify(payload) }),

  reportTopAccounts: (limit = 10) => request(`/reports/top-accounts?limit=${limit}`),
  reportFailedReasons: () => request('/reports/failed-reasons'),
  reportDailySummary: () => request('/reports/daily-summary'),
  reportHighVolume: (min = 1) => request(`/reports/high-volume?min=${min}`),
  reportCustomerHistory: (customerId) =>
    request(`/reports/customer-history?customerId=${encodeURIComponent(customerId)}`),
};
