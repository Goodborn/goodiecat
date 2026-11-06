// Goodiecat additions to the page.

// Links to the server's own addresses (goodiecat: server-addresses) follow
// the address this page was opened on. Open the dashboard at home and they
// point at the LAN IP; open it over Tailscale and they point at the Tailscale
// address, with the same config. Only done when the page was opened on a
// host:port, since behind a reverse proxy the services' ports aren't reachable.
function followPageHost(root) {
    const own = (pageData.serverAddresses || []).map(a => a.toLowerCase());
    const here = location.hostname.toLowerCase();
    if (own.length === 0 || !location.port || own.includes(here)) return;

    const links = root.matches?.("a[href]") ? [root] : root.querySelectorAll?.("a[href]") || [];
    for (const link of links) {
        let url;
        try { url = new URL(link.href); } catch { continue; }
        if (!own.includes(url.hostname.toLowerCase())) continue;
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
        if (json.ok) removedPorts = new Set(json.ports);
    } catch {}
    hideRemovedLinks();
}

export function setupGoodiecat() {
    followPageHost(document.body);
    refreshRemovedPorts();
    setInterval(refreshRemovedPorts, 30000);
    new MutationObserver(changes => {
        for (const change of changes) {
            if (change.type === "attributes") followPageHost(change.target);
            else change.addedNodes.forEach(node => node.nodeType === 1 && followPageHost(node));
        }
        if (removedPorts.size) hideRemovedLinks();
    }).observe(document.body, { subtree: true, childList: true, attributes: true, attributeFilter: ["href"] });

    document.addEventListener("click", openRowLink);
}
