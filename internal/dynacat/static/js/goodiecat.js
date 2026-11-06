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

export function setupGoodiecat() {
    followPageHost(document.body);
    new MutationObserver(changes => {
        for (const change of changes) {
            if (change.type === "attributes") followPageHost(change.target);
            else change.addedNodes.forEach(node => node.nodeType === 1 && followPageHost(node));
        }
    }).observe(document.body, { subtree: true, childList: true, attributes: true, attributeFilter: ["href"] });

    document.addEventListener("click", openRowLink);
}
