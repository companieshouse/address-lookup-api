const assert = require("node:assert/strict");
const { readFileSync } = require("node:fs");
const { resolve } = require("node:path");
const { test } = require("node:test");
const { runInNewContext } = require("node:vm");

const staticDirectory = resolve(__dirname, "../../main/resources/static");
const script = readFileSync(resolve(staticDirectory, "dashboard.js"), "utf8");
const html = readFileSync(resolve(staticDirectory, "index.html"), "utf8");

function node(tagName) {
    return {
        tagName, children: [], textContent: "", hidden: false, disabled: false, attributes: {}, listeners: {},
        append(...children) { this.children.push(...children); },
        replaceChildren(...children) { this.children = children; },
        setAttribute(name, value) { this.attributes[name] = value; },
        addEventListener(name, callback) { this.listeners[name] = callback; },
    };
}

function page(fetch, versions = []) {
    const nodes = Object.fromEntries([...html.matchAll(/id="([^"]+)"/g)].map((match) => [match[1], node("div")]));
    const errors = [];
    const requests = [];
    const loaded = runInNewContext(script, {
        document: { getElementById: (id) => nodes[id], createElement: node, querySelectorAll: () => [] },
        fetch: (url, options) => {
            requests.push(url);
            return url.startsWith("api/os-downloads?")
            ? Promise.resolve({ ok: true, json: async () => ({
                packageId: "os-package", name: "OS package", asOf: "2026-11-26T10:00:00Z",
                total: versions.length,
                versions: versions.slice(
                    Number(new URLSearchParams(url.split("?")[1]).get("offset")),
                    new URLSearchParams(url.split("?")[1]).get("all") === "true" ? undefined
                        : Number(new URLSearchParams(url.split("?")[1]).get("offset")) + 10),
            }) })
            : fetch(url, options);
        },
        Intl, AbortSignal,
        console: { error: (...args) => errors.push(args) },
    });
    return { nodes, errors, requests, loaded, refresh: () => nodes["refresh-button"].listeners.click() };
}

function snapshot() {
    return {
        asOf: "2026-11-26T10:00:00Z", historyFrom: "2026-10-27T10:00:00Z", historyDays: 30,
        lastUpdated: "2026-11-25T02:14:00Z",
        tables: [
            { dataset: "gb", tableName: "gb_v2", totalRows: 100, lastUpdated: "2026-11-25T02:14:00Z" },
            { dataset: "isl", tableName: "isl_v2", totalRows: 0, lastUpdated: "2026-11-25T02:14:00Z" },
        ],
        updates: [{
            releaseId: "<script>not executable</script>", packageId: null, versionId: "version-1", mode: "FULL",
            completedAt: "2026-11-25T02:14:00Z",
            tables: [{ dataset: "gb", totalRows: 100, added: null, deleted: null, updated: null }],
        }],
    };
}

function text(element) {
    return element.textContent + element.children.map(text).join(" ");
}

test("renders recorded counts, identifiers and unknown change totals without injecting HTML", async () => {
    const dashboard = page(async (url, options) => {
        assert.equal(url, "api/overview?days=30");
        assert.equal(options.cache, "no-store");
        return { ok: true, json: async () => snapshot() };
    });
    await dashboard.loaded;
    assert.equal(dashboard.nodes["dashboard-data"].hidden, false);
    assert.equal(dashboard.nodes["total-rows"].textContent, "100");
    assert.equal(dashboard.nodes["success-count"].textContent, "1");
    assert.match(text(dashboard.nodes["table-metrics"]), /isl_v2 0/);
    assert.match(text(dashboard.nodes["activity-list"]), /Not recorded/);
    assert.match(text(dashboard.nodes["activity-list"]), /<script>not executable<\/script>/);
    assert.equal(dashboard.nodes["activity-list"].children[0].tagName, "details");
    assert.equal(dashboard.errors.length, 0);
});

test("shows empty history and unknown metrics rather than invented counts", async () => {
    const data = snapshot();
    data.tables = [{ dataset: "gb", tableName: "gb_v2", totalRows: null, lastUpdated: null }];
    data.updates = [];
    data.lastUpdated = null;
    const dashboard = page(async () => ({ ok: true, json: async () => data }));
    await dashboard.loaded;
    assert.equal(dashboard.nodes["total-rows"].textContent, "Not recorded");
    assert.equal(dashboard.nodes["last-updated"].textContent, "Not recorded");
    assert.equal(dashboard.nodes["history-empty"].hidden, false);
    assert.equal(dashboard.nodes["tables-empty"].hidden, true);
    assert.match(text(dashboard.nodes["table-metrics"]), /Not recorded/);
});

test("shows no enabled datasets without reporting zero address rows", async () => {
    const data = snapshot();
    data.tables = [];
    const dashboard = page(async () => ({ ok: true, json: async () => data }));
    await dashboard.loaded;
    assert.equal(dashboard.nodes["total-rows"].textContent, "Not recorded");
    assert.equal(dashboard.nodes["tables-empty"].hidden, false);
});

test("hides stale data on failed refresh and recovers on retry", async () => {
    let failed = false;
    const dashboard = page(async () => ({ ok: !failed, status: 503, json: async () => snapshot() }));
    await dashboard.loaded;
    failed = true;
    await dashboard.refresh();
    assert.equal(dashboard.nodes["dashboard-data"].hidden, true);
    assert.equal(dashboard.nodes["load-error"].hidden, false);
    assert.match(dashboard.nodes["load-error"].textContent, /could not be loaded/);
    assert.equal(dashboard.nodes["refresh-button"].disabled, false);
    assert.equal(dashboard.errors.length, 1);
    failed = false;
    await dashboard.refresh();
    assert.equal(dashboard.nodes["dashboard-data"].hidden, false);
    assert.equal(dashboard.nodes["load-error"].hidden, true);
});

test("reports network failures and keeps refresh available", async () => {
    const dashboard = page(async () => { throw new Error("Connection failed"); });
    await dashboard.loaded;
    assert.equal(dashboard.nodes["dashboard-data"].hidden, true);
    assert.equal(dashboard.nodes["load-error"].hidden, false);
    assert.equal(dashboard.nodes["refresh-button"].disabled, false);
});

test("clearly identifies demo release history", async () => {
    const data = snapshot();
    data.updates[0].releaseId = "dashboard-demo-1";
    const dashboard = page(async () => ({ ok: true, json: async () => data }));
    await dashboard.loaded;
    assert.equal(dashboard.nodes["demo-notice"].hidden, false);
});

function publishedVersions(size) {
    return Array.from({ length: size }, (_, index) => ({
        versionId: `version-${index}`, createdOn: "2026-11-26T00:00:00Z", supplyType: "COU", format: "CSV",
    }));
}

test("shows 10 OS versions initially, then another 10 and a final partial batch", async () => {
    const dashboard = page(async () => ({ ok: true, json: async () => snapshot() }), publishedVersions(25));
    await dashboard.loaded;
    assert.equal(dashboard.nodes["os-versions"].children.length, 10);
    assert.equal(dashboard.nodes["os-load-all"].textContent, "Load all (15 remaining)");
    await dashboard.nodes["os-load-more"].listeners.click();
    assert.equal(dashboard.nodes["os-versions"].children.length, 20);
    assert.equal(dashboard.nodes["os-load-more"].textContent, "Load more (5)");
    await dashboard.nodes["os-load-more"].listeners.click();
    assert.equal(dashboard.nodes["os-versions"].children.length, 25);
    assert.equal(dashboard.nodes["os-load-more"].hidden, true);
    assert.equal(dashboard.nodes["os-load-all"].hidden, true);
    assert.equal(dashboard.nodes["os-visible-count"].textContent, "Showing 25 of 25 versions");
    assert.equal(dashboard.nodes["os-versions"].children[24].children[0].textContent, "version-24");
});

test("load all displays remaining OS versions and refresh resets to 10 without duplicates", async () => {
    const dashboard = page(async () => ({ ok: true, json: async () => snapshot() }), publishedVersions(30));
    await dashboard.loaded;
    await dashboard.nodes["os-load-all"].listeners.click();
    assert.equal(dashboard.nodes["os-versions"].children.length, 30);
    assert.equal(dashboard.nodes["os-load-all"].hidden, true);
    await dashboard.refresh();
    assert.equal(dashboard.nodes["os-versions"].children.length, 10);
    assert.equal(dashboard.nodes["os-load-all"].textContent, "Load all (20 remaining)");
});

test("hides OS pagination controls for zero or at most 10 versions", async () => {
    for (const size of [0, 4, 10]) {
        const dashboard = page(async () => ({ ok: true, json: async () => snapshot() }), publishedVersions(size));
        await dashboard.loaded;
        assert.equal(dashboard.nodes["os-versions"].children.length, size);
        assert.equal(dashboard.nodes["os-load-more"].hidden, true);
        assert.equal(dashboard.nodes["os-load-all"].hidden, true);
    }
});

test("show less collapses to 10 and re-expands cached results without requesting them again", async () => {
    const dashboard = page(async () => ({ ok: true, json: async () => snapshot() }), publishedVersions(30));
    await dashboard.loaded;
    await dashboard.nodes["os-load-all"].listeners.click();
    dashboard.nodes["os-show-less"].listeners.click();
    assert.equal(dashboard.nodes["os-versions"].children.length, 10);
    assert.equal(dashboard.nodes["os-show-less"].hidden, true);
    assert.equal(dashboard.nodes["os-load-all"].textContent, "Load all (20 remaining)");
    const requests = dashboard.requests.length;
    await dashboard.nodes["os-load-more"].listeners.click();
    assert.equal(dashboard.nodes["os-versions"].children.length, 20);
    await dashboard.nodes["os-load-all"].listeners.click();
    assert.equal(dashboard.nodes["os-versions"].children.length, 30);
    assert.equal(dashboard.requests.length, requests);
});

test("history selector requests both endpoints for 90 and 30 days and resets pagination", async () => {
    const dashboard = page(async () => ({ ok: true, json: async () => snapshot() }), publishedVersions(30));
    await dashboard.loaded;
    await dashboard.nodes["os-load-all"].listeners.click();
    for (const days of [90, 30]) {
        dashboard.nodes["history-days"].value = String(days);
        await dashboard.nodes["history-days"].listeners.change();
        assert.ok(dashboard.requests.includes(`api/overview?days=${days}`));
        assert.ok(dashboard.requests.includes(`api/os-downloads?offset=0&all=false&days=${days}`));
        assert.equal(dashboard.nodes["os-versions"].children.length, 10);
        assert.equal(dashboard.nodes["extended-history"].hidden, days !== 90);
    }
});
