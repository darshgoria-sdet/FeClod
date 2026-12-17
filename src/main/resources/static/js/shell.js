// The side menu and the light/dark choice, the same on every page. Loaded in <head>, so the
// theme is set before anything is drawn.
(function () {
    'use strict';
    const root = document.documentElement;
    const system = window.matchMedia('(prefers-color-scheme: dark)');
    const saved = () => { try { return localStorage.getItem('theme'); } catch (e) { return null; } };
    const apply = () => { root.dataset.theme = saved() || (system.matches ? 'dark' : 'light'); };
    apply();
    system.addEventListener('change', apply);

    const icon = (paths) => '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">' + paths + '</svg>';
    const PAGES = [
        ['/plans', 'Test plans', icon('<rect x="4" y="4" width="16" height="16" rx="2"/><path d="m8 9 1.2 1.2L11.5 8M8 15l1.2 1.2 2.3-2.3M14.5 9.5H17M14.5 15.5H17"/>')],
        ['/', 'Recorder', icon('<rect x="7" y="3" width="10" height="18" rx="2"/><circle cx="12" cy="11" r="2.2" fill="currentColor"/><path d="M11 18h2"/>')],
        ['/setup', 'Setup', icon('<path d="M4 7h9M17 7h3M4 17h3M11 17h9"/><circle cx="15" cy="7" r="2"/><circle cx="9" cy="17" r="2"/>')],
    ];

    async function spend() {
        const box = document.getElementById('railSpend');
        if (!box || document.hidden) return;
        try {
            const res = await fetch('/api/spend');
            if (!res.ok) return;
            const s = await res.json();
            box.innerHTML = '<b></b><span></span>';
            box.firstChild.textContent = '$' + s.dollars.toFixed(2);
            box.lastChild.textContent = s.budget ? 'of $' + s.budget + ' today' : 'today';
            box.title = 'Estimated AI cost today from this laptop, ' + s.calls + ' calls';
        } catch (e) { /* the server is restarting; the next look will do */ }
    }

    document.addEventListener('DOMContentLoaded', () => {
        const rail = document.createElement('nav');
        rail.className = 'rail';
        rail.setAttribute('aria-label', 'Main');
        rail.innerHTML = '<svg class="rail-mark" viewBox="0 0 34 34" aria-hidden="true">'
            + '<rect x="2" y="2" width="30" height="30" rx="8" fill="#f0b92d"/>'
            + '<path d="M10 25V9h13M10 16.5h10" fill="none" stroke="#241c42" stroke-width="3.6" stroke-linecap="round" stroke-linejoin="round"/></svg>'
            + PAGES.map(([href, name, svg]) => '<a href="' + href + '"' + (location.pathname === href ? ' aria-current="page"' : '') + '>' + svg + name + '</a>').join('')
            + '<div class="rail-space"></div><div class="rail-spend" id="railSpend"></div>'
            + '<button type="button" id="themeBtn"></button>';
        document.body.prepend(rail);
        const button = document.getElementById('themeBtn');
        const label = () => {
            const dark = root.dataset.theme === 'dark';
            button.innerHTML = (dark ? icon('<circle cx="12" cy="12" r="4"/><path d="M12 3v2M12 19v2M3 12h2M19 12h2M5.6 5.6 7 7M17 17l1.4 1.4M18.4 5.6 17 7M7 17l-1.4 1.4"/>')
                : icon('<path d="M20 14.5A8 8 0 0 1 9.500 4a8 8 0 1 0 10.500 10.500z"/>')) + (dark ? 'Light' : 'Dark');
        };
        label();
        system.addEventListener('change', label);
        button.onclick = () => {
            const next = root.dataset.theme === 'dark' ? 'light' : 'dark';
            try { localStorage.setItem('theme', next); } catch (e) { /* only this page then */ }
            root.dataset.theme = next;
            label();
        };
        spend();
        setInterval(spend, 20000);
    });
})();
