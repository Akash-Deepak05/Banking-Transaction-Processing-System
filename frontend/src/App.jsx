import React, { useEffect, useRef, useState } from 'react';
import { bankingApi } from './api/bankingApi';

const fmtINR = (val) => {
  if (val === null || val === undefined) return '—';
  return `₹${Number(val).toLocaleString('en-IN', { minimumFractionDigits: 2, maximumFractionDigits: 2 })}`;
};

const statusBadgeClass = (status) => {
  if (status === 'SUCCESS' || status === 'ACTIVE' || status === 'UP') return 'badge badge-success';
  if (status === 'DUPLICATE' || status === 'PENDING') return 'badge badge-warn';
  if (status === 'REJECTED' || status === 'FAILED' || status === 'INACTIVE') return 'badge badge-danger';
  return 'badge badge-muted';
};

export default function App() {
  const [tab, setTab] = useState('transactions');
  const [health, setHealth] = useState('CHECKING');
  const [accounts, setAccounts] = useState([]);
  const [customers, setCustomers] = useState([]);
  const [transactions, setTransactions] = useState([]);
  const [busy, setBusy] = useState(false);

  // Transaction form state
  const [opType, setOpType] = useState('DEPOSIT');
  const [txnId, setTxnId] = useState('');
  const [sourceAcc, setSourceAcc] = useState('ACC1001');
  const [destAcc, setDestAcc] = useState('ACC2001');
  const [amount, setAmount] = useState('1500.00');
  const [channel, setChannel] = useState('INTERNET_BANKING');
  const [note, setNote] = useState('');
  const [txnOutcome, setTxnOutcome] = useState(null);

  // Simulations state
  const [concResult, setConcResult] = useState(null);
  const [idemResult, setIdemResult] = useState(null);

  // Reports state
  const [reportKey, setReportKey] = useState('top-accounts');
  const [reportMin, setReportMin] = useState(1);
  const [reportCustId, setReportCustId] = useState('CUST001');
  const [reportRows, setReportRows] = useState([]);
  const [reportError, setReportError] = useState(null);

  const loadDashboard = async () => {
    try {
      const [h, accs, custs, txns] = await Promise.all([
        bankingApi.health(),
        bankingApi.listAccounts(),
        bankingApi.listCustomers(),
        bankingApi.listTransactions(50),
      ]);
      setHealth(h.status || 'UP');
      setAccounts(accs);
      setCustomers(custs);
      setTransactions(txns);
    } catch {
      setHealth('DOWN');
    }
  };

  useEffect(() => {
    loadDashboard();
  }, []);

  const reportRequest = useRef(0);
  const loadReport = async (key = reportKey) => {
    const request = ++reportRequest.current;
    setReportError(null);
    setReportRows([]);
    try {
      let rows = [];
      if (key === 'top-accounts') rows = await bankingApi.reportTopAccounts(10);
      if (key === 'failed-reasons') rows = await bankingApi.reportFailedReasons();
      if (key === 'daily-summary') rows = await bankingApi.reportDailySummary();
      if (key === 'high-volume') rows = await bankingApi.reportHighVolume(reportMin);
      if (key === 'customer-history') rows = await bankingApi.reportCustomerHistory(reportCustId);
      if (request === reportRequest.current) setReportRows(rows);
    } catch (e) {
      if (request !== reportRequest.current) return;
      setReportError(e.message);
      setReportRows([]);
    }
  };

  useEffect(() => {
    if (tab === 'reports') loadReport();
  }, [tab, reportKey]);

  const handleSubmitTxn = async (e) => {
    e.preventDefault();
    setBusy(true);
    setTxnOutcome(null);
    try {
      let res;
      if (opType === 'DEPOSIT') {
        res = await bankingApi.deposit({
          transactionId: txnId || undefined,
          destAccountId: destAcc,
          amount,
          channel,
          referenceNote: note || undefined,
        });
      } else if (opType === 'WITHDRAWAL') {
        res = await bankingApi.withdraw({
          transactionId: txnId || undefined,
          sourceAccountId: sourceAcc,
          amount,
          channel,
          referenceNote: note || undefined,
        });
      } else {
        res = await bankingApi.transfer({
          transactionId: txnId || undefined,
          sourceAccountId: sourceAcc,
          destAccountId: destAcc,
          amount,
          channel,
          referenceNote: note || undefined,
        });
      }
      setTxnOutcome({ ok: true, data: res });
      await loadDashboard();
    } catch (err) {
      setTxnOutcome({ ok: false, data: err.payload || { status: 'FAILED', message: err.message } });
      await loadDashboard();
    } finally {
      setBusy(false);
    }
  };

  const handleRunConcurrency = async () => {
    setBusy(true);
    try {
      const res = await bankingApi.runConcurrencySimulation();
      setConcResult(res);
      await loadDashboard();
    } catch (err) {
      setConcResult({ error: err.message });
    } finally {
      setBusy(false);
    }
  };

  const handleRunIdempotency = async () => {
    setBusy(true);
    try {
      const res = await bankingApi.runIdempotencySimulation({ accountId: sourceAcc, amount: '500.00' });
      setIdemResult(res);
      await loadDashboard();
    } catch (err) {
      setIdemResult({ error: err.message });
    } finally {
      setBusy(false);
    }
  };

  const totalBalance = accounts.reduce((acc, a) => acc + Number(a.balance || 0), 0);
  const activeCount = accounts.filter((a) => a.status === 'ACTIVE').length;

  return (
    <div className="app-shell">
      <header className="header">
        <div>
          <h1>Banking Transaction Processing System</h1>
          <p className="subtitle">Java 17 HttpServer REST API · PostgreSQL · Pessimistic Locking · React UI</p>
        </div>
        <div className="header-meta">
          <span className={statusBadgeClass(health)}>API: {health}</span>
          <button className="btn btn-secondary" onClick={loadDashboard}>Refresh</button>
        </div>
      </header>

      <section className="stats-row">
        <div className="stat-card">
          <div className="stat-label">Accounts</div>
          <div className="stat-value">{accounts.length} <span style={{ fontSize: '0.85rem', color: 'var(--muted)' }}>({activeCount} active)</span></div>
        </div>
        <div className="stat-card">
          <div className="stat-label">Total Ledger Balance</div>
          <div className="stat-value">{fmtINR(totalBalance)}</div>
        </div>
        <div className="stat-card">
          <div className="stat-label">Recent Transactions</div>
          <div className="stat-value">{transactions.length}</div>
        </div>
        <div className="stat-card">
          <div className="stat-label">Customers</div>
          <div className="stat-value">{customers.length}</div>
        </div>
      </section>

      <nav className="tabs">
        <button className={`tab-btn ${tab === 'transactions' ? 'active' : ''}`} onClick={() => setTab('transactions')}>
          Transactions
        </button>
        <button className={`tab-btn ${tab === 'accounts' ? 'active' : ''}`} onClick={() => setTab('accounts')}>
          Accounts & Ledger
        </button>
        <button className={`tab-btn ${tab === 'concurrency' ? 'active' : ''}`} onClick={() => setTab('concurrency')}>
          Concurrency & Idempotency Lab
        </button>
        <button className={`tab-btn ${tab === 'reports' ? 'active' : ''}`} onClick={() => setTab('reports')}>
          SQL Reports (1–5)
        </button>
      </nav>

      {tab === 'transactions' && (
        <div className="grid-2">
          <div className="card">
            <h2 style={{ marginTop: 0 }}>Execute Transaction</h2>
            <form className="form-grid" onSubmit={handleSubmitTxn}>
              <label>
                Operation Type
                <select value={opType} onChange={(e) => setOpType(e.target.value)}>
                  <option value="DEPOSIT">DEPOSIT</option>
                  <option value="WITHDRAWAL">WITHDRAWAL</option>
                  <option value="TRANSFER">TRANSFER</option>
                </select>
              </label>

              {(opType === 'WITHDRAWAL' || opType === 'TRANSFER') && (
                <label>
                  Source Account
                  <select value={sourceAcc} onChange={(e) => setSourceAcc(e.target.value)}>
                    {accounts.map((a) => (
                      <option key={a.account_id} value={a.account_id}>
                        {a.account_id} — {a.customer_name} ({fmtINR(a.balance)}, {a.status})
                      </option>
                    ))}
                  </select>
                </label>
              )}

              {(opType === 'DEPOSIT' || opType === 'TRANSFER') && (
                <label>
                  Destination Account
                  <select value={destAcc} onChange={(e) => setDestAcc(e.target.value)}>
                    {accounts.map((a) => (
                      <option key={a.account_id} value={a.account_id}>
                        {a.account_id} — {a.customer_name} ({fmtINR(a.balance)}, {a.status})
                      </option>
                    ))}
                  </select>
                </label>
              )}

              <label>
                Amount (INR)
                <input type="number" step="0.01" min="0.01" value={amount} onChange={(e) => setAmount(e.target.value)} required />
              </label>

              <label>
                Channel
                <select value={channel} onChange={(e) => setChannel(e.target.value)}>
                  <option value="INTERNET_BANKING">INTERNET_BANKING</option>
                  <option value="MOBILE_BANKING">MOBILE_BANKING</option>
                  <option value="ATM">ATM</option>
                  <option value="BRANCH">BRANCH</option>
                </select>
              </label>

              <label>
                Transaction ID (optional — reuse an ID to test idempotency)
                <div className="row-inline">
                  <input
                    style={{ flex: 1 }}
                    placeholder="Auto-generated if blank"
                    value={txnId}
                    onChange={(e) => setTxnId(e.target.value)}
                  />
                  {txnOutcome?.data?.transactionId && (
                    <button
                      type="button"
                      className="btn btn-secondary"
                      onClick={() => setTxnId(txnOutcome.data.transactionId)}
                    >
                      Reuse Last ID
                    </button>
                  )}
                </div>
              </label>

              <label>
                Reference Note (optional)
                <input placeholder="e.g. Rent transfer" value={note} onChange={(e) => setNote(e.target.value)} />
              </label>

              <button className="btn" type="submit" disabled={busy}>
                {busy ? 'Processing...' : `Submit ${opType}`}
              </button>
            </form>
          </div>

          <div className="card">
            <h2 style={{ marginTop: 0 }}>Transaction Response</h2>
            {!txnOutcome ? (
              <p className="subtitle">Submit a deposit, withdrawal, or transfer to inspect the JDBC commit/rollback outcome.</p>
            ) : (
              <div className="result-box">
                <div style={{ display: 'flex', justifyContent: 'space-between', marginBottom: 10 }}>
                  <span className="mono">{txnOutcome.data.transactionId || 'N/A'}</span>
                  <span className={statusBadgeClass(txnOutcome.data.status)}>{txnOutcome.data.status}</span>
                </div>
                {txnOutcome.ok ? (
                  <>
                    <div>Balance Before: <strong>{fmtINR(txnOutcome.data.balanceBefore)}</strong></div>
                    <div>Balance After: <strong>{fmtINR(txnOutcome.data.balanceAfter)}</strong></div>
                  </>
                ) : (
                  <>
                    <div>Error Category: <strong>{txnOutcome.data.errorCategory || 'ERROR'}</strong></div>
                    <div style={{ color: '#fca5a5', marginTop: 4 }}>{txnOutcome.data.message}</div>
                  </>
                )}
              </div>
            )}

            <h3 style={{ marginTop: 22, marginBottom: 8 }}>Last 5 Transactions</h3>
            <div className="table-wrap">
              <table>
                <thead>
                  <tr>
                    <th>Txn ID</th>
                    <th>Type</th>
                    <th>Amount</th>
                    <th>Status</th>
                  </tr>
                </thead>
                <tbody>
                  {transactions.slice(0, 5).map((t) => (
                    <tr key={t.transaction_id}>
                      <td className="mono">{t.transaction_id}</td>
                      <td>{t.transaction_type}</td>
                      <td>{fmtINR(t.amount)}</td>
                      <td><span className={statusBadgeClass(t.status)}>{t.status}</span></td>
                    </tr>
                  ))}
                </tbody>
              </table>
            </div>
          </div>
        </div>
      )}

      {tab === 'accounts' && (
        <div className="grid-2" style={{ gridTemplateColumns: '1fr' }}>
          <div className="card">
            <h2 style={{ marginTop: 0 }}>Accounts</h2>
            <div className="table-wrap">
              <table>
                <thead>
                  <tr>
                    <th>Account ID</th>
                    <th>Customer</th>
                    <th>Type</th>
                    <th>Balance</th>
                    <th>Status</th>
                  </tr>
                </thead>
                <tbody>
                  {accounts.map((a) => (
                    <tr key={a.account_id}>
                      <td className="mono">{a.account_id}</td>
                      <td>{a.customer_name} ({a.customer_id})</td>
                      <td>{a.account_type}</td>
                      <td><strong>{fmtINR(a.balance)}</strong></td>
                      <td><span className={statusBadgeClass(a.status)}>{a.status}</span></td>
                    </tr>
                  ))}
                </tbody>
              </table>
            </div>
          </div>

          <div className="card">
            <h2 style={{ marginTop: 0 }}>Transaction & Audit Ledger</h2>
            <div className="table-wrap">
              <table>
                <thead>
                  <tr>
                    <th>Txn ID</th>
                    <th>Type</th>
                    <th>Source → Dest</th>
                    <th>Amount</th>
                    <th>Status</th>
                    <th>Duration</th>
                    <th>Thread</th>
                    <th>Reason / Note</th>
                  </tr>
                </thead>
                <tbody>
                  {transactions.map((t) => (
                    <tr key={t.transaction_id}>
                      <td className="mono">{t.transaction_id}</td>
                      <td>{t.transaction_type}</td>
                      <td className="mono">{t.source_account_id || '—'} → {t.dest_account_id || '—'}</td>
                      <td>{fmtINR(t.amount)}</td>
                      <td><span className={statusBadgeClass(t.status)}>{t.status}</span></td>
                      <td>{t.duration_ms != null ? `${t.duration_ms} ms` : '—'}</td>
                      <td className="mono">{t.thread_name || '—'}</td>
                      <td>{t.error_message || t.reference_note || '—'}</td>
                    </tr>
                  ))}
                </tbody>
              </table>
            </div>
          </div>
        </div>
      )}

      {tab === 'concurrency' && (
        <div className="grid-2">
          <div className="card">
            <h2 style={{ marginTop: 0 }}>Mandatory Concurrency Race</h2>
            <p className="subtitle">
              Resets <code>ACC_CONC</code> to <strong>₹10,000.00</strong> and fires two simultaneous
              withdrawals (<strong>₹7,000</strong> and <strong>₹5,000</strong>) across 2 worker threads using <code>SELECT FOR UPDATE</code>.
            </p>
            <button className="btn" onClick={handleRunConcurrency} disabled={busy}>
              {busy ? 'Running Race...' : 'Run ₹10,000 Race Test'}
            </button>

            {concResult?.error && <p role="alert">{concResult.error}</p>}
            {concResult && !concResult.error && (
              <div className="result-box">
                <div style={{ display: 'flex', justifyContent: 'space-between', marginBottom: 10 }}>
                  <span>Successes: <strong>{concResult.successCount} / 2</strong></span>
                  <span className={concResult.invariantPreserved ? 'badge badge-success' : 'badge badge-danger'}>
                    {concResult.invariantPreserved ? 'INVARIANT PRESERVED' : 'INVARIANT VIOLATED'}
                  </span>
                </div>
                <div style={{ marginBottom: 10 }}>
                  Opening: <strong>{fmtINR(concResult.openingBalance)}</strong> → Final: <strong>{fmtINR(concResult.finalBalance)}</strong>
                </div>
                {concResult.results?.map((r) => (
                  <div key={r.transactionId} style={{ padding: '8px 0', borderTop: '1px solid var(--border)' }}>
                    <div style={{ display: 'flex', justifyContent: 'space-between' }}>
                      <span className="mono">{r.transactionId} ({fmtINR(r.amount)})</span>
                      <span className={statusBadgeClass(r.status)}>{r.status}</span>
                    </div>
                    <div className="subtitle">Thread: {r.thread} {r.message ? `· ${r.message}` : ''}</div>
                  </div>
                ))}
              </div>
            )}
          </div>

          <div className="card">
            <h2 style={{ marginTop: 0 }}>Idempotency Verification</h2>
            <p className="subtitle">
              Submits the exact same <code>transactionId</code> twice for a <strong>₹500.00</strong> deposit
              to <code>{sourceAcc}</code>. Proves only one balance update occurs.
            </p>
            <button className="btn" onClick={handleRunIdempotency} disabled={busy}>
              {busy ? 'Testing...' : 'Run Duplicate ID Test'}
            </button>

            {idemResult?.error && <p role="alert">{idemResult.error}</p>}
            {idemResult && !idemResult.error && (
              <div className="result-box">
                <div style={{ display: 'flex', justifyContent: 'space-between', marginBottom: 10 }}>
                  <span className="mono">{idemResult.transactionId}</span>
                  <span className={idemResult.idempotencyPreserved ? 'badge badge-success' : 'badge badge-danger'}>
                    {idemResult.idempotencyPreserved ? 'NO DOUBLE CREDIT' : 'FAILED'}
                  </span>
                </div>
                <div>Successful postings: <strong>{idemResult.successfulPostings}</strong></div>
                <div>Balance Before: <strong>{fmtINR(idemResult.balanceBefore)}</strong></div>
                <div>Balance After: <strong>{fmtINR(idemResult.balanceAfter)}</strong></div>
                <div style={{ marginTop: 8 }}>
                  Attempt 1: <span className={statusBadgeClass(idemResult.firstAttempt?.status)}>{idemResult.firstAttempt?.status}</span>
                </div>
                <div style={{ marginTop: 6 }}>
                  Attempt 2: <span className={statusBadgeClass(idemResult.secondAttempt?.status)}>{idemResult.secondAttempt?.status}</span>
                  <span className="subtitle"> {idemResult.secondAttempt?.message}</span>
                </div>
              </div>
            )}
          </div>
        </div>
      )}

      {tab === 'reports' && (
        <div className="card">
          <div className="row-inline" style={{ justifyContent: 'space-between', marginBottom: 14 }}>
            <div className="tabs" style={{ marginBottom: 0 }}>
              <button className={`tab-btn ${reportKey === 'top-accounts' ? 'active' : ''}`} onClick={() => setReportKey('top-accounts')}>
                1. Top 10 Accounts
              </button>
              <button className={`tab-btn ${reportKey === 'failed-reasons' ? 'active' : ''}`} onClick={() => setReportKey('failed-reasons')}>
                2. Failed by Reason
              </button>
              <button className={`tab-btn ${reportKey === 'daily-summary' ? 'active' : ''}`} onClick={() => setReportKey('daily-summary')}>
                3. Daily by Type
              </button>
              <button className={`tab-btn ${reportKey === 'high-volume' ? 'active' : ''}`} onClick={() => setReportKey('high-volume')}>
                4. Accounts &gt; N Txns
              </button>
              <button className={`tab-btn ${reportKey === 'customer-history' ? 'active' : ''}`} onClick={() => setReportKey('customer-history')}>
                5. Customer History
              </button>
            </div>

            <div className="row-inline">
              {reportKey === 'high-volume' && (
                <label>
                  Min N
                  <input type="number" min="0" value={reportMin} onChange={(e) => setReportMin(Number(e.target.value))} style={{ width: 90 }} />
                </label>
              )}
              {reportKey === 'customer-history' && (
                <label>
                  Customer
                  <select value={reportCustId} onChange={(e) => setReportCustId(e.target.value)}>
                    {customers.map((c) => (
                      <option key={c.customer_id} value={c.customer_id}>{c.customer_id} — {c.full_name}</option>
                    ))}
                  </select>
                </label>
              )}
              <button className="btn" onClick={() => loadReport(reportKey)}>Run Query</button>
            </div>
          </div>

          {reportError && <div style={{ color: '#f87171' }}>{reportError}</div>}

          {reportRows.length === 0 ? (
            <p className="subtitle">No rows returned yet. Execute transactions or run the Concurrency Lab first.</p>
          ) : (
            <div className="table-wrap">
              <table>
                <thead>
                  <tr>
                    {Object.keys(reportRows[0]).map((col) => <th key={col}>{col}</th>)}
                  </tr>
                </thead>
                <tbody>
                  {reportRows.map((row, idx) => (
                    <tr key={idx}>
                      {Object.values(row).map((val, i) => (
                        <td key={i} className="mono">{val === null || val === undefined ? '—' : String(val)}</td>
                      ))}
                    </tr>
                  ))}
                </tbody>
              </table>
            </div>
          )}
        </div>
      )}
    </div>
  );
}
