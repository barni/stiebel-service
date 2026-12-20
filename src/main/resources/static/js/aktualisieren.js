// Updates the page in place every n seconds (data-aktualisieren on <body>) instead of reloading it: fetches the same
// address and morphs <main> with idiomorph, so scroll position, an open tooltip, folded areas and the course dialog
// stay as they are. Not in a hidden tab, at once when it is shown again. Without a network the page stays as it is.
// After a new version of the service the style sheet or the scripts differ: then the page is loaded as a whole once,
// as new content with the old style sheet does not fit together.
(() => {
  const sekunden = Number(document.body.dataset.aktualisieren);
  if (!sekunden || typeof Idiomorph === 'undefined') return;
  let laeuft = false;
  // Style sheets and scripts as the server delivers them. Taken from the fetched pages only, not from the live
  // document, so a style element added at run time does not count as a new version.
  let kopf = null;
  const kopfVon = d => [...d.querySelectorAll('style')].map(s => s.textContent).join('\n') + '\n'
    + [...d.querySelectorAll('script[src], link[rel=stylesheet]')].map(e => e.getAttribute('src') || e.getAttribute('href')).join('\n');
  // Values that light up briefly when they change; numbers count to the new value
  const WERTE = '.kachel-wert, .zahl-wert, .jetzt-zustand, .s-wert, .sch-wert';
  const ruhig = matchMedia('(prefers-reduced-motion: reduce)').matches;
  // The text of the value itself, without the unit in a child element
  const knoten = el => el.firstChild && el.firstChild.nodeType === 3 ? el.firstChild : null;
  const lesen = el => { const k = knoten(el); return k ? k.data : el.textContent; };
  // "1.234,5" or "-3" with an optional unit behind it; null if the text is not a number
  const zahl = text => {
    const m = /^(-?[0-9.]*[0-9](?:,([0-9]+))?)(.*)$/.exec(text.trim());
    if (!m || /[0-9]/.test(m[3])) return null;
    return {wert: Number(m[1].replace(/[.]/g, '').replace(',', '.')), stellen: m[2] ? m[2].length : 0, rest: m[3]};
  };
  const zaehlen = (el, alt, neu, text) => {
    const k = knoten(el);
    if (!k) return;
    const beginn = performance.now(), dauer = 600;
    const schritt = jetzt => {
      // The next update replaced the value meanwhile: leave it alone
      if (!el.isConnected || knoten(el) !== k || el.dataset.ziel !== text) return;
      const anteil = Math.min(1, (jetzt - beginn) / dauer);
      if (anteil >= 1) { k.data = text; delete el.dataset.ziel; return; }
      const w = alt.wert + (neu.wert - alt.wert) * (1 - Math.pow(1 - anteil, 3));
      k.data = w.toLocaleString('de-DE', {minimumFractionDigits: neu.stellen, maximumFractionDigits: neu.stellen}) + neu.rest;
      requestAnimationFrame(schritt);
    };
    el.dataset.ziel = text;
    requestAnimationFrame(schritt);
  };
  const merken = () => {
    const vorher = new Map();
    // A value that still counts is taken with its target, not with the number in between
    document.querySelectorAll(WERTE).forEach(el => vorher.set(el, el.dataset.ziel || lesen(el)));
    return vorher;
  };
  const zeigen = vorher => {
    if (ruhig) return;
    vorher.forEach((alt, el) => {
      if (!el.isConnected) return;
      delete el.dataset.ziel;
      const text = lesen(el);
      if (text === alt) return;
      el.classList.remove('wert-neu');
      // Reading the size starts the animation again for a value that changes twice in a row
      void el.getBoundingClientRect();
      el.classList.add('wert-neu');
      if (el.classList.contains('jetzt-zustand')) {
        const karte = el.closest('.jetzt');
        if (karte) { karte.classList.remove('gewechselt'); void karte.offsetWidth; karte.classList.add('gewechselt'); }
        return;
      }
      const a = zahl(alt), n = zahl(text);
      if (a && n && a.rest === n.rest) zaehlen(el, a, n, text);
    });
  };
  const aktualisieren = async () => {
    if (document.hidden || laeuft) return;
    laeuft = true;
    try {
      const antwort = await fetch(location.href, {cache: 'no-store', credentials: 'same-origin'});
      // The session ran out: load the page, which leads to the login form
      if (antwort.status === 401) { location.reload(); return; }
      if (!antwort.ok) return;
      const neu = new DOMParser().parseFromString(await antwort.text(), 'text/html');
      const main = neu.querySelector('main');
      if (!main) return;
      const kopfNeu = kopfVon(neu);
      if (kopf !== null && kopf !== kopfNeu) { location.reload(); return; }
      kopf = kopfNeu;
      const vorher = merken();
      Idiomorph.morph(document.querySelector('main'), main, {
        callbacks: {
          // Whether a folded area is open belongs to the reader, not to the server
          beforeAttributeUpdated: (name, node) => !(name === 'open' && node.tagName === 'DETAILS')
        }
      });
      zeigen(vorher);
      // An area the server opens because of a problem opens here too
      document.querySelectorAll('details[data-erzwingen]').forEach(d => { d.open = true; });
      document.title = neu.title;
      // Page scripts that change the page, e.g. a search filter, apply themselves again
      document.dispatchEvent(new Event('aktualisiert'));
    } catch (e) {
      // no answer, keep the page
    } finally {
      laeuft = false;
    }
  };
  setInterval(aktualisieren, sekunden * 1000);
  document.addEventListener('visibilitychange', aktualisieren);
})();
