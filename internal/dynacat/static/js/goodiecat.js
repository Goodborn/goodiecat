// Goodiecat additions to the page.

// Links to the server's own addresses (goodiecat: server-addresses) follow
// the address this page was opened on. Open the dashboard at home and they
// point at the LAN IP; open it over Tailscale and they point at the Tailscale
// address, with the same config. Only done when the page was opened on a
// host:port, since behind a reverse proxy the services' ports aren't reachable.
//
// In the services list this works without that setting too: a container's link
// to a home address on a port this computer publishes is this computer, even
// when the router has given it a new address since the link was written.
let ownPorts = new Set();
const homeAddress = /^(localhost|127\.\d+\.\d+\.\d+|10\.\d+\.\d+\.\d+|192\.168\.\d+\.\d+|172\.(1[6-9]|2\d|3[01])\.\d+\.\d+)$/;

function followPageHost(root) {
    const own = (pageData.serverAddresses || []).map(a => a.toLowerCase());
    const here = location.hostname.toLowerCase();
    if (!location.port) return;

    const links = root.matches?.("a[href]") ? [root] : root.querySelectorAll?.("a[href]") || [];
    for (const link of links) {
        let url;
        try { url = new URL(link.href); } catch { continue; }
        const host = url.hostname.toLowerCase();
        if (host === here) continue;
        if (!own.includes(host) && !(homeAddress.test(host) && ownPorts.has(Number(url.port)) && link.closest(".widget-type-docker-containers"))) continue;
        url.hostname = location.hostname;
        if (link.href !== url.href) link.href = url.href;
    }
}

// A service row in the Docker containers list opens its page wherever it's
// clicked or tapped, not only on the name. (The Goodiecat app shows its own
// panel for a row instead.)
function openRowLink(event) {
    if (window.GoodiecatApp || event.defaultPrevented || event.button !== 0) return;
    const row = event.target.closest(".docker-container");
    if (!row || event.target.closest("a, button")) return;
    const link = row.querySelector("a[href]");
    if (link) link.click();
}

// Links to containers that have been removed (not just stopped) disappear:
// a bookmark, a monitor tile, any link to this server on a port that only a
// deleted container used. The server works out which ports those are.
let removedPorts = new Set();

function isOwnHost(host) {
    host = host.toLowerCase();
    return host === location.hostname.toLowerCase() || host === "localhost" || host === "127.0.0.1"
        || (pageData.serverAddresses || []).some(a => a.toLowerCase() === host);
}

function hideRemovedLinks() {
    for (const link of document.querySelectorAll(".widget a[href]")) {
        if (link.closest(".widget-type-docker-containers, .widget-type-search")) continue;
        let url;
        try { url = new URL(link.href); } catch { continue; }
        const port = Number(url.port || (url.protocol === "https:" ? 443 : 80));
        const item = link.closest("li") || link;
        const gone = removedPorts.has(port) && isOwnHost(url.hostname);
        if (gone !== item.hasAttribute("data-gc-removed")) item.toggleAttribute("data-gc-removed", gone);
    }
    // a group or widget left with nothing in it goes too
    for (const list of document.querySelectorAll(".widget ul.list")) {
        const items = list.querySelectorAll(":scope > li");
        const empty = items.length > 0 && [...items].every(li => li.hasAttribute("data-gc-removed"));
        const group = list.closest(".bookmarks-group") || list;
        group.toggleAttribute("data-gc-removed", empty);
    }
    for (const widget of document.querySelectorAll(".widget-type-bookmarks, .widget-type-monitor")) {
        const lists = widget.querySelectorAll("ul.list");
        const empty = lists.length > 0 && [...lists].every(l => (l.closest(".bookmarks-group") || l).hasAttribute("data-gc-removed"));
        widget.toggleAttribute("data-gc-removed", empty);
    }
}

async function refreshRemovedPorts() {
    try {
        const res = await fetch(`${pageData.baseURL}/api/goodiecat/removed-ports`, { credentials: "same-origin" });
        const json = await res.json();
        if (json.ok) {
            removedPorts = new Set(json.ports);
            ownPorts = new Set(json.own || []);
            followPageHost(document.body);
        }
    } catch {}
    hideRemovedLinks();
}

// Live CPU and memory under each service's name. The list itself redraws
// every few seconds, so the last numbers are kept and put straight back.
let usage = null;

// most containers use a sliver of the machine; a square-root scale keeps
// small numbers visible (1% fills a tenth, 25% half) while big ones still stand out
const barWidth = pct => Math.min(100, Math.sqrt(Math.max(0, pct) / 100) * 100).toFixed(1);

function formatMemory(bytes) {
    if (bytes >= 1024 ** 3) return (bytes / 1024 ** 3).toFixed(bytes >= 10 * 1024 ** 3 ? 0 : 1) + " GB";
    return Math.max(1, Math.round(bytes / 1024 ** 2)) + " MB";
}

function formatCPU(pct) {
    if (pct < 0.01) return "0%";
    return (pct < 1 ? pct.toFixed(2) : pct < 10 ? pct.toFixed(1) : pct.toFixed(0)) + "%";
}

const ICON_CPU = '<svg viewBox="0 0 16 16" fill="none" stroke="currentColor" stroke-width="1.5" aria-hidden="true"><rect x="4" y="4" width="8" height="8" rx="1.5"/><path d="M6.5 1.5v2M9.5 1.5v2M6.5 12.5v2M9.5 12.5v2M1.5 6.5h2M1.5 9.5h2M12.5 6.5h2M12.5 9.5h2"/></svg>';
const ICON_MEM = '<svg viewBox="0 0 16 16" fill="none" stroke="currentColor" stroke-width="1.5" aria-hidden="true"><rect x="1.5" y="4.5" width="13" height="6" rx="1"/><path d="M4.5 10.5v2M8 10.5v2M11.5 10.5v2M4.5 7v1M8 7v1M11.5 7v1"/></svg>';

// one quiet line: chip icon + CPU, memory icon + RAM; a value turns amber,
// then red, when that container gets heavy
function meter(kind, label, pct, text, warn, bad) {
    const level = pct >= bad ? " gc-usage-bad" : pct >= warn ? " gc-usage-warn" : "";
    return `<span class="gc-usage-meter gc-usage-${kind}${level}" title="${label}">`
        + (kind === "cpu" ? ICON_CPU : ICON_MEM) + `<span class="gc-usage-value">${text}</span></span>`;
}

function showUsage() {
    if (!usage) return;
    for (const el of document.querySelectorAll("[data-gc-usage]")) {
        const s = usage.get(el.dataset.gcUsage);
        if (!s || s.state !== "running" || el.dataset.gcState !== "running") continue;
        const cpu = s.cpu_percent;
        const html = meter("cpu", "CPU", cpu, formatCPU(cpu), 50, 80)
            + meter("mem", "RAM", s.memory_percent, formatMemory(s.memory_bytes), 25, 50);
        // compare with what was last written, not innerHTML: the browser
        // re-serialises the SVG icons, which would rewrite (and re-trigger
        // the page's change watcher) forever
        if (el.dataset.gcShown !== html) {
            el.dataset.gcShown = html;
            el.innerHTML = html;
            el.classList.add("gc-usage-live");
        }
    }
}

// Sort (status: problems first then A-Z / CPU / RAM) and "Running only" for the services list, added to
// the widget's header and remembered in this browser.
const VIEW_KEY = "goodiecat-services-view";
let view = { sort: "name", running: false };
try { view = { ...view, ...JSON.parse(localStorage.getItem(VIEW_KEY) || "{}") }; } catch {}

function saveView() {
    try { localStorage.setItem(VIEW_KEY, JSON.stringify(view)); } catch {}
}

function addServiceTools() {
    for (const widget of document.querySelectorAll(".widget-type-docker-containers")) {
        const header = widget.querySelector(".widget-header");
        if (!header || header.querySelector(".gc-tools")) continue;
        const tools = document.createElement("div");
        tools.className = "gc-tools";
        tools.innerHTML =
            `<div class="gc-seg" role="group" aria-label="Sort services">`
            + [["name", "Status"], ["cpu", "CPU"], ["mem", "RAM"]].map(([k, l]) =>
                `<button type="button" data-gc-sort="${k}" aria-pressed="${view.sort === k}">${l}</button>`).join("")
            + `</div><button type="button" class="gc-chip" data-gc-running aria-pressed="${view.running}">Running only</button>`;
        tools.addEventListener("click", e => {
            const b = e.target.closest("button");
            if (!b) return;
            if (b.dataset.gcSort) view.sort = b.dataset.gcSort;
            else view.running = !view.running;
            saveView();
            document.querySelectorAll("[data-gc-sort]").forEach(x => x.setAttribute("aria-pressed", x.dataset.gcSort === view.sort));
            document.querySelectorAll("[data-gc-running]").forEach(x => x.setAttribute("aria-pressed", view.running));
            applyServiceView();
        });
        header.appendChild(tools);
    }
}

function applyServiceView() {
    for (const list of document.querySelectorAll(".widget-type-docker-containers ul.dynamic-columns")) {
        const rows = [...list.children].filter(li => li.matches(".docker-container"));
        if (!rows.length) continue;
        rows.forEach((li, i) => { if (!li.dataset.gcOrder) li.dataset.gcOrder = i; });
        const info = li => {
            const el = li.querySelector("[data-gc-usage]");
            const running = !el || el.dataset.gcState === "running";
            const s = el && usage && usage.get(el.dataset.gcUsage);
            return { running, cpu: s ? s.cpu_percent : -1, mem: s ? s.memory_bytes : -1, order: +li.dataset.gcOrder };
        };
        for (const li of rows) {
            const hide = view.running && !info(li).running;
            if (hide !== li.hasAttribute("data-gc-filtered")) li.toggleAttribute("data-gc-filtered", hide);
        }
        const key = view.sort === "cpu" ? "cpu" : view.sort === "mem" ? "mem" : null;
        const sorted = [...rows].sort((a, b) => {
            const x = info(a), y = info(b);
            if (key) {
                if (x.running !== y.running) return x.running ? -1 : 1;
                if (y[key] !== x[key]) return y[key] - x[key];
            }
            return x.order - y.order;
        });
        // only touch the DOM when the order really changes (it's watched)
        if (sorted.some((li, i) => li !== rows[i])) sorted.forEach(li => list.appendChild(li));
    }
}

async function refreshUsage() {
    if (!document.querySelector("[data-gc-usage]") || document.hidden) return;
    try {
        const res = await fetch(`${pageData.baseURL}/api/goodiecat/containers/stats`, { credentials: "same-origin" });
        const json = await res.json();
        if (!json.ok) return;
        // until Docker has answered once, every number is zero: keep waiting
        if (!json.data.some(c => c.memory_bytes > 0)) {
            setTimeout(refreshUsage, 2500);
            return;
        }
        usage = new Map(json.data.map(c => [c.name, c]));
        showUsage();
        applyServiceView();
    } catch {}
}

export function setupGoodiecat() {
    addServiceTools();
    applyServiceView();
    refreshUsage();
    setInterval(refreshUsage, 10000);
    document.addEventListener("visibilitychange", refreshUsage);
    followPageHost(document.body);
    refreshRemovedPorts();
    setInterval(refreshRemovedPorts, 30000);
    new MutationObserver(changes => {
        for (const change of changes) {
            if (change.type === "attributes") followPageHost(change.target);
            else change.addedNodes.forEach(node => node.nodeType === 1 && followPageHost(node));
        }
        if (removedPorts.size) hideRemovedLinks();
        if (usage) showUsage();
        addServiceTools();
        applyServiceView();
    }).observe(document.body, { subtree: true, childList: true, attributes: true, attributeFilter: ["href"] });

    document.addEventListener("click", openRowLink);
}
