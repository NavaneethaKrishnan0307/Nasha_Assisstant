/**
 * Renders the Nasha Assistant Dataset & Supabase Management Dashboard (GET /admin/database).
 * Strictly client-safe: contains ZERO server secrets (`SUPABASE_SECRET_KEY` never leaves Worker).
 */
export function renderAdminDatabaseDashboardHtml({ authRequired = false } = {}) {
  return `<!DOCTYPE html>
<html lang="en">
<head>
  <meta charset="UTF-8" />
  <meta name="viewport" content="width=device-width, initial-scale=1.0" />
  <title>Nasha Assistant — Supabase Cloud Database &amp; Dataset Dashboard</title>
  <style>
    :root {
      --bg: #0b1120;
      --card: #111827;
      --border: #1f2937;
      --text: #e5e7eb;
      --muted: #9ca3af;
      --accent: #38bdf8;
      --ok: #22c55e;
      --warn: #f59e0b;
      --err: #ef4444;
    }
    * { box-sizing: border-box; }
    body {
      margin: 0;
      font-family: -apple-system, BlinkMacSystemFont, "Segoe UI", Roboto, sans-serif;
      background: var(--bg);
      color: var(--text);
      line-height: 1.5;
      padding: 24px;
    }
    .container { max-width: 1180px; margin: 0 auto; }
    header {
      display: flex;
      flex-wrap: wrap;
      justify-content: space-between;
      align-items: center;
      gap: 12px;
      margin-bottom: 24px;
      padding-bottom: 16px;
      border-bottom: 1px solid var(--border);
    }
    h1 { font-size: 1.5rem; margin: 0; color: #f9fafb; }
    .subtitle { color: var(--muted); font-size: 0.9rem; margin-top: 4px; }
    .actions { display: flex; flex-wrap: wrap; gap: 10px; align-items: center; }
    button {
      background: #1d4ed8;
      color: #fff;
      border: 0;
      border-radius: 8px;
      padding: 9px 14px;
      font-size: 0.875rem;
      font-weight: 600;
      cursor: pointer;
    }
    button.secondary { background: #1f2937; color: var(--text); border: 1px solid #374151; }
    button:hover { opacity: 0.92; }
    button:disabled { opacity: 0.5; cursor: not-allowed; }
    .grid {
      display: grid;
      grid-template-columns: repeat(auto-fit, minmax(210px, 1fr));
      gap: 14px;
      margin-bottom: 20px;
    }
    .card {
      background: var(--card);
      border: 1px solid var(--border);
      border-radius: 12px;
      padding: 16px;
    }
    .card h2 {
      font-size: 0.95rem;
      color: var(--muted);
      margin: 0 0 8px 0;
      text-transform: uppercase;
      letter-spacing: 0.04em;
    }
    .metric { font-size: 1.7rem; font-weight: 700; color: #f9fafb; }
    .pill {
      display: inline-block;
      padding: 2px 9px;
      border-radius: 999px;
      font-size: 0.78rem;
      font-weight: 600;
    }
    .pill.ok { background: rgba(34, 197, 94, 0.16); color: var(--ok); }
    .pill.warn { background: rgba(245, 158, 11, 0.16); color: var(--warn); }
    .pill.err { background: rgba(239, 68, 68, 0.16); color: var(--err); }
    table {
      width: 100%;
      border-collapse: collapse;
      font-size: 0.86rem;
    }
    th, td {
      text-align: left;
      padding: 8px 10px;
      border-bottom: 1px solid var(--border);
    }
    th { color: var(--muted); font-weight: 600; }
    .two-col {
      display: grid;
      grid-template-columns: repeat(auto-fit, minmax(360px, 1fr));
      gap: 16px;
      margin-bottom: 20px;
    }
    textarea, input, select {
      width: 100%;
      background: #0f172a;
      color: var(--text);
      border: 1px solid #374151;
      border-radius: 8px;
      padding: 8px 10px;
      font-size: 0.86rem;
      margin-top: 4px;
    }
    label { display: block; font-size: 0.82rem; color: var(--muted); margin-bottom: 10px; }
    pre {
      background: #020617;
      border: 1px solid var(--border);
      border-radius: 8px;
      padding: 12px;
      overflow-x: auto;
      font-size: 0.8rem;
      color: #cbd5e1;
      max-height: 260px;
    }
  </style>
</head>
<body>
  <div class="container">
    <header>
      <div>
        <h1>Nasha Assistant — Supabase Cloud Database Dashboard</h1>
        <div class="subtitle">Permanent PostgreSQL &amp; Cloud Storage management (independent of local PC or Chrome)</div>
      </div>
      <div class="actions">
        ${authRequired ? '<input id="adminToken" type="password" placeholder="X-Admin-Token" style="width:190px;margin:0" />' : ""}
        <button class="secondary" onclick="loadStatus()">Refresh Status</button>
        <button class="secondary" onclick="runSetup()">Verify Schema &amp; Buckets</button>
        <button onclick="runRefresh()">Run Stale Check &amp; Refresh</button>
        <button class="secondary" onclick="backupKv()">Backup KV -&gt; Storage</button>
      </div>
    </header>

    <div id="statusBanner" class="card" style="margin-bottom:20px;">
      <strong>Connection:</strong> <span id="connPill" class="pill warn">Checking...</span>
      <span id="connDetails" style="margin-left:10px;color:var(--muted);font-size:0.86rem;"></span>
    </div>

    <div class="grid" id="summaryCards"></div>

    <div class="two-col">
      <div class="card">
        <h2>Platform Product Counts</h2>
        <table>
          <thead><tr><th>Platform</th><th>Stored Products</th></tr></thead>
          <tbody id="platformBody"><tr><td colspan="2">Loading...</td></tr></tbody>
        </table>
      </div>
      <div class="card">
        <h2>Cloud Storage Buckets (Private)</h2>
        <table>
          <thead><tr><th>Bucket</th><th>Reachable</th><th>Objects</th></tr></thead>
          <tbody id="bucketBody"><tr><td colspan="3">Loading...</td></tr></tbody>
        </table>
      </div>
    </div>

    <div class="two-col">
      <div class="card">
        <h2>Scheduled Refresh Jobs</h2>
        <table>
          <thead><tr><th>Job</th><th>Interval (min)</th><th>Status</th><th>Last Run</th></tr></thead>
          <tbody id="refreshBody"><tr><td colspan="4">Loading...</td></tr></tbody>
        </table>
      </div>
      <div class="card">
        <h2>Recent Dataset Import Jobs</h2>
        <table>
          <thead><tr><th>Dataset</th><th>Format</th><th>Imported / Failed</th><th>Status</th></tr></thead>
          <tbody id="importsBody"><tr><td colspan="4">Loading...</td></tr></tbody>
        </table>
      </div>
    </div>

    <div class="card" style="margin-bottom:20px;">
      <h2>Batch Import Training / Catalogue Dataset</h2>
      <div class="two-col" style="margin-bottom:0;">
        <div>
          <label>Dataset Name <input id="dsName" value="nasha_training_batch" /></label>
          <label>Dataset Type
            <select id="dsType">
              <option value="training_examples">training_examples</option>
              <option value="product_matching_examples">product_matching_examples</option>
              <option value="intent_classification_examples">intent_classification_examples</option>
              <option value="price_comparison_examples">price_comparison_examples</option>
              <option value="booking_link_examples">booking_link_examples</option>
              <option value="conversation_examples">conversation_examples</option>
              <option value="products">products</option>
              <option value="train_schedules">train_schedules</option>
            </select>
          </label>
          <label>Format
            <select id="dsFormat">
              <option value="jsonl">jsonl</option>
              <option value="json">json</option>
              <option value="csv">csv</option>
              <option value="parquet">parquet (Storage archive)</option>
            </select>
          </label>
          <button onclick="submitImport()">Import Batch to Supabase</button>
        </div>
        <div>
          <label>Dataset Payload (JSON / JSONL / CSV)
            <textarea id="dsContent" rows="8" placeholder='{"category":"shopping","input_text":"Amul milk 500ml price","output_text":"Comparing Blinkit, Zepto, Instamart..."}'></textarea>
          </label>
        </div>
      </div>
    </div>

    <div class="card">
      <h2>Operation Output</h2>
      <pre id="opLog">Ready.</pre>
    </div>
  </div>

  <script>
    function authHeaders(extra = {}) {
      const tokenEl = document.getElementById("adminToken");
      const headers = { ...extra };
      if (tokenEl && tokenEl.value.trim()) {
        headers["X-Admin-Token"] = tokenEl.value.trim();
      }
      return headers;
    }
    function logOut(obj) {
      document.getElementById("opLog").textContent =
        typeof obj === "string" ? obj : JSON.stringify(obj, null, 2);
    }
    async function loadStatus() {
      try {
        const res = await fetch("/api/supabase/status", { headers: authHeaders() });
        const data = await res.json();
        const pill = document.getElementById("connPill");
        const details = document.getElementById("connDetails");
        if (data.connected && data.schemaReady) {
          pill.className = "pill ok";
          pill.textContent = "Connected & Schema Ready";
        } else if (data.connected) {
          pill.className = "pill warn";
          pill.textContent = "Connected (Schema Incomplete)";
        } else {
          pill.className = "pill err";
          pill.textContent = "Disconnected";
        }
        const c = data.connection || {};
        details.textContent =
          "Tables: " + (c.existingTableCount ?? 0) + "/" + (c.requiredTableCount ?? 37) +
          " | Latency: " + (c.latencyMs ?? "-") + "ms | Stale products: " +
          (data.counts?.productsStale ?? 0);

        const counts = data.counts || {};
        const cards = [
          ["Products", counts.productsTotal ?? 0],
          ["Price Observations", counts.priceObservations ?? 0],
          ["Cinema Records", (counts.cinemaMovies ?? 0) + " mov / " + (counts.cinemaShowtimes ?? 0) + " shows"],
          ["Bus Trips / Fares", (counts.busTrips ?? 0) + " / " + (counts.busFares ?? 0)],
          ["Train Schedules", counts.trainSchedules ?? 0],
          ["Training Examples", counts.trainingExamplesTotal ?? 0],
          ["Failed Imports", counts.failedImportJobs ?? 0]
        ];
        document.getElementById("summaryCards").innerHTML = cards
          .map(([label, val]) => '<div class="card"><h2>' + label + '</h2><div class="metric">' + val + '</div></div>')
          .join("");

        const pMap = counts.productsByPlatform || {};
        document.getElementById("platformBody").innerHTML = Object.entries(pMap)
          .map(([k, v]) => "<tr><td>" + k + "</td><td>" + v + "</td></tr>")
          .join("") || '<tr><td colspan="2">No platform rows yet</td></tr>';

        const buckets = data.storage?.buckets || [];
        document.getElementById("bucketBody").innerHTML = buckets
          .map((b) => "<tr><td>" + b.bucket + "</td><td>" + (b.reachable ? "Yes" : "No") + "</td><td>" + b.objectCount + "</td></tr>")
          .join("") || '<tr><td colspan="3">No storage data</td></tr>';

        const jobs = data.refreshJobs || [];
        document.getElementById("refreshBody").innerHTML = jobs
          .map((j) => "<tr><td>" + j.job_key + "</td><td>" + j.interval_minutes + "</td><td>" + (j.last_status || "PENDING") + "</td><td>" + (j.last_run_at || "-") + "</td></tr>")
          .join("") || '<tr><td colspan="4">No refresh records</td></tr>';

        const imps = data.recentImports || [];
        document.getElementById("importsBody").innerHTML = imps
          .map((im) => "<tr><td>" + im.dataset_name + "</td><td>" + im.format + "</td><td>" + im.imported_records + " / " + im.failed_records + "</td><td>" + im.status + "</td></tr>")
          .join("") || '<tr><td colspan="4">No imports yet</td></tr>';

        logOut(data);
      } catch (err) {
        logOut("Error loading status: " + err.message);
      }
    }
    async function runSetup() {
      const res = await fetch("/api/supabase/setup", { method: "POST", headers: authHeaders() });
      logOut(await res.json());
      await loadStatus();
    }
    async function runRefresh() {
      const res = await fetch("/api/supabase/refresh", {
        method: "POST",
        headers: authHeaders({ "Content-Type": "application/json" }),
        body: JSON.stringify({ domain: "all", force: true, markStaleOnly: true })
      });
      logOut(await res.json());
      await loadStatus();
    }
    async function backupKv() {
      const res = await fetch("/api/supabase/backup-kv", { method: "POST", headers: authHeaders() });
      logOut(await res.json());
      await loadStatus();
    }
    async function submitImport() {
      const res = await fetch("/api/supabase/import", {
        method: "POST",
        headers: authHeaders({ "Content-Type": "application/json" }),
        body: JSON.stringify({
          datasetName: document.getElementById("dsName").value,
          datasetType: document.getElementById("dsType").value,
          format: document.getElementById("dsFormat").value,
          content: document.getElementById("dsContent").value
        })
      });
      logOut(await res.json());
      await loadStatus();
    }
    loadStatus();
  </script>
</body>
</html>`;
}
