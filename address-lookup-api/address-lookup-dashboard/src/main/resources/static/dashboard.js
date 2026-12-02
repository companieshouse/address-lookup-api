"use strict";

const byId = (id) => document.getElementById(id);
const numberFormat = new Intl.NumberFormat("en-GB");
const dateFormat = new Intl.DateTimeFormat("en-GB", {
    timeZone: "UTC", dateStyle: "medium", timeStyle: "short",
});
const count = (value) => value === null ? "Not recorded" : numberFormat.format(BigInt(value));
const date = (value) => value === null ? "Not recorded" : dateFormat.format(new Date(value));
let historyDays = 30;
let refreshing = false;

function element(tag, text, className) {
    const node = document.createElement(tag);
    if (text !== undefined) node.textContent = text;
    if (className) node.className = className;
    return node;
}

function metricRow(table) {
    const row = element("tr");
    const heading = element("th");
    heading.scope = "row";
    heading.append(element("code", table.tableName));
    row.append(heading, element("td", count(table.totalRows), "number"), element("td", date(table.lastUpdated)));
    return row;
}

function identifier(label, value) {
    const group = element("div");
    group.append(element("dt", label), element("dd", value === null ? "Not recorded" : value));
    return group;
}

function activity(update) {
    const details = element("details", undefined, "card activity");
    const summary = element("summary");
    const title = element("span", undefined, "activity-title");
    title.append(element("strong", update.mode === "FULL" ? "Initial update" : "Change update"),
        element("span", `Completed ${date(update.completedAt)} UTC`, "muted"));
    summary.append(title, element("span", "Completed", "badge badge-success"), element("span", "Details", "expand-hint"));
    const body = element("div", undefined, "activity-body");
    const identifiers = element("dl", undefined, "identifiers");
    identifiers.append(identifier("Release ID", update.releaseId),
        identifier("Package ID", update.packageId), identifier("Version ID", update.versionId));
    body.append(identifiers);
    if (update.tables.length === 0) {
        body.append(element("p", "Per-table row counts: Not recorded", "muted"));
    } else {
        const scroll = element("div", undefined, "table-scroll");
        scroll.tabIndex = 0;
        scroll.setAttribute("role", "region");
        scroll.setAttribute("aria-label", `Change breakdown for release ${update.releaseId}`);
        const table = element("table");
        table.append(element("caption", "Change breakdown by table ingested"));
        const head = element("thead");
        const headers = element("tr");
        ["Dataset", "Total rows after update", "Added", "Deleted", "Updated"].forEach((label, index) => {
            const heading = element("th", label, index > 0 ? "number" : undefined);
            heading.scope = "col";
            headers.append(heading);
        });
        head.append(headers);
        const rows = element("tbody");
        update.tables.forEach((change) => {
            const row = element("tr");
            const heading = element("th");
            heading.scope = "row";
            heading.append(element("code", change.dataset));
            row.append(heading);
            [change.totalRows, change.added, change.deleted, change.updated].forEach((value) => {
                row.append(element("td", count(value), "number"));
            });
            rows.append(row);
        });
        table.append(head, rows);
        scroll.append(table);
        body.append(scroll);
    }
    details.append(summary, body);
    return details;
}

function render(snapshot) {
    byId("demo-notice").hidden = !snapshot.updates.some((update) => update.releaseId.startsWith("dashboard-demo-"));
    const completeCounts = snapshot.tables.length > 0 && snapshot.tables.every((table) => table.totalRows !== null);
    byId("total-rows").textContent = completeCounts
        ? numberFormat.format(snapshot.tables.reduce((total, table) => total + BigInt(table.totalRows), 0n))
        : "Not recorded";
    byId("table-count").textContent = `Across ${snapshot.tables.length} enabled datasets`;
    byId("last-updated").textContent = date(snapshot.lastUpdated);
    byId("success-count").textContent = String(snapshot.updates.length);
    byId("table-metrics").replaceChildren(...snapshot.tables.map(metricRow));
    byId("tables-empty").hidden = snapshot.tables.length !== 0;
    byId("activity-list").replaceChildren(...snapshot.updates.map(activity));
    byId("activity-count").textContent = `${snapshot.updates.length} updates`;
    byId("history-empty").hidden = snapshot.updates.length !== 0;
    byId("history-description").textContent =
        `Last ${snapshot.historyDays} days \u00b7 ${date(snapshot.historyFrom)} to ${date(snapshot.asOf)} UTC \u00b7 newest first`;
    byId("load-status").textContent = `Loaded ${date(snapshot.asOf)} UTC`;
    byId("dashboard-data").hidden = false;
}

async function loadDashboard() {
    byId("dashboard-data").hidden = true;
    byId("load-error").hidden = true;
    byId("load-status").textContent = "Loading dashboard data...";
    try {
        const response = await fetch(`api/overview?days=${historyDays}`, { cache: "no-store", signal: AbortSignal.timeout(15000) });
        if (!response.ok) throw new Error(`Dashboard request failed (${response.status})`);
        render(await response.json());
    } catch (error) {
        console.error("Unable to load dashboard data", error);
        byId("dashboard-data").hidden = true;
        byId("load-status").textContent = "Dashboard data unavailable";
        byId("load-error").textContent =
            "Dashboard data could not be loaded. Check the database connection or contact the service team, then use Refresh data to retry.";
        byId("load-error").hidden = false;
    }
}

const osPageSize = 10;
let osVersions = [];
let osVisibleCount = 0;
let osTotal = 0;
let osLoading = false;

function showOsVersions(limit) {
    const nextCount = Math.min(limit, osVersions.length);
    if (nextCount < osVisibleCount) {
        byId("os-versions").replaceChildren();
        osVisibleCount = 0;
    }
    byId("os-versions").append(...osVersions.slice(osVisibleCount, nextCount).map((version) => {
        const row = element("tr");
        const heading = element("th", version.versionId);
        heading.scope = "row";
        row.append(heading, element("td", date(version.createdOn)),
            element("td", version.supplyType), element("td", version.format));
        return row;
    }));
    osVisibleCount = nextCount;
    const remaining = osTotal - osVisibleCount;
    byId("os-visible-count").textContent = `Showing ${osVisibleCount} of ${osTotal} versions`;
    byId("os-load-more").hidden = remaining === 0;
    byId("os-load-all").hidden = remaining === 0;
    byId("os-show-less").hidden = osVisibleCount <= osPageSize;
    byId("os-load-more").textContent = `Load more (${Math.min(osPageSize, remaining)})`;
    byId("os-load-all").textContent = `Load all (${remaining} remaining)`;
}

async function loadOsMetadata(more = false, all = false) {
    if (osLoading) return;
    osLoading = true;
    byId("os-load-more").disabled = true;
    byId("os-load-all").disabled = true;
    byId("os-show-less").disabled = true;
    byId("history-days").disabled = true;
    byId("refresh-button").disabled = true;
    if (!more) {
        byId("os-metadata").hidden = true;
        osVersions = [];
        osVisibleCount = 0;
        osTotal = 0;
        byId("os-versions").replaceChildren();
        byId("os-load-more").hidden = true;
        byId("os-load-all").hidden = true;
        byId("os-show-less").hidden = true;
    }
    byId("os-status").textContent = "Loading OS metadata...";
    try {
        const url = `api/os-downloads?offset=${more ? osVersions.length : 0}&all=${all}&days=${historyDays}`;
        const response = await fetch(url, { cache: "no-store", signal: AbortSignal.timeout(30000) });
        if (!response.ok) {
            const problem = await response.json();
            throw new Error(problem.detail || "OS metadata is unavailable.");
        }
        const data = await response.json();
        byId("os-package").replaceChildren(identifier("Package ID", data.packageId), identifier("Package name", data.name));
        osVersions.push(...data.versions);
        osTotal = data.total;
        showOsVersions(osVersions.length);
        byId("os-status").textContent = osTotal
            ? `OS metadata fetched ${date(data.asOf)} UTC`
            : `No CSV versions were published in the last ${historyDays} days.`;
        byId("os-metadata").hidden = false;
    } catch (error) {
        console.error("Unable to load OS metadata", error);
        byId("os-status").textContent = error.message;
    } finally {
        osLoading = false;
        byId("os-load-more").disabled = false;
        byId("os-load-all").disabled = false;
        byId("os-show-less").disabled = false;
        if (!refreshing) {
            byId("history-days").disabled = false;
            byId("refresh-button").disabled = false;
        }
    }
}

byId("os-load-more").addEventListener("click", () => osVisibleCount < osVersions.length
    ? showOsVersions(osVisibleCount + osPageSize) : loadOsMetadata(true));
byId("os-load-all").addEventListener("click", () => osVersions.length === osTotal
    ? showOsVersions(osTotal) : loadOsMetadata(true, true));
byId("os-show-less").addEventListener("click", () => showOsVersions(osPageSize));

async function reloadDashboard() {
    if (refreshing || osLoading) return;
    refreshing = true;
    byId("history-days").disabled = true;
    byId("refresh-button").disabled = true;
    await Promise.all([loadDashboard(), loadOsMetadata()]);
    refreshing = false;
    byId("history-days").disabled = false;
    byId("refresh-button").disabled = false;
}

byId("history-days").addEventListener("change", () => {
    historyDays = Number(byId("history-days").value);
    document.querySelectorAll(".history-days-label").forEach((label) => { label.textContent = String(historyDays); });
    byId("extended-history").hidden = historyDays !== 90;
    return reloadDashboard();
});
byId("refresh-button").addEventListener("click", reloadDashboard);
reloadDashboard();
