'use strict';
(async () => {
  const $ = id => document.getElementById(id);
  const stage = $('stage'), screen = $('screen'), hover = $('hover'), controls = $('controls'), note = $('note'), lookBox = $('look');
  const demo = await (await fetch('screens/demo.json')).json();
  const TILE = 64, ATLAS = 32, DOUBLE_CLICK = 500;
  const narrow = matchMedia('(max-width: 700px)');
  let shape, name, look, under, shown = 0, noteTimer, last = { id: '', at: 0 };

  for (const l of demo.looks) lookBox.add(new Option(l.label, l.id));
  const file = (id, l = look) => `screens/${shape}/${id}.${l}.webp`;
  // Some screens of the narrow window have a height of their own.
  const size = (id = name) => ({ width: demo.shapes[shape].width, height: demo.shapes[shape].screens[id]?.height || demo.shapes[shape].height });
  const at = (el, [x, y, w, h]) => {
    const { width, height } = size();
    el.style.cssText = `left:${x / width * 100}%;top:${y / height * 100}%;width:${w / width * 100}%;height:${h / height * 100}%`;
  };
  // The next picture is fetched when the pointer reaches a control, so most clicks show it at once.
  const ready = new Map();
  function load(url) {
    if (!ready.has(url)) {
      const image = new Image();
      image.src = url;
      ready.set(url, image.decode().then(() => image, () => { ready.delete(url); throw new Error(url); }));
      if (ready.size > 40) ready.delete(ready.keys().next().value);
    }
    return ready.get(url);
  }
  function say(text) {
    note.textContent = text;
    note.classList.add('on');
    clearTimeout(noteTimer);
    noteTimer = setTimeout(() => note.classList.remove('on'), 2200);
  }
  function place() {
    const { width, height } = size();
    const room = stage.parentElement.clientWidth - (narrow.matches ? 0 : 32);
    // As wide as the page allows. On a laptop the whole window also fits under the heading.
    const fit = narrow.matches ? room : Math.min(room, Math.max(640, (innerHeight - stage.offsetTop - 16) * width / height), width * 1.25);
    stage.style.width = fit + 'px';
    stage.style.height = fit * height / width + 'px';
  }
  const link = (id, l) => `#${id}${l === demo.looks[0].id ? '' : '/' + l}`;
  function go(id, l = look, replace = false) {
    const url = link(id, l);
    if (replace) { history.replaceState(null, '', url); read(); } else if (location.hash !== url) location.hash = url; else read();
  }
  function read() {
    const [id, l] = decodeURIComponent(location.hash.slice(1)).split('/');
    const screens = demo.shapes[shape].screens;
    show(Object.hasOwn(screens, id) ? id : demo.start, demo.looks.some(x => x.id === l) ? l : demo.looks[0].id);
  }
  async function show(id, l) {
    const turn = ++shown;
    stage.setAttribute('aria-busy', 'true');
    let image;
    try { image = await load(file(id, l)); } catch { if (turn === shown) say('This screen could not be loaded. Try again.'); return; }
    if (turn !== shown) return;
    const focused = document.activeElement?.closest?.('#controls') ? document.activeElement.getAttribute('aria-label') : null;
    const before = name;
    name = id; look = l; lookBox.value = l;
    const data = demo.shapes[shape].screens[id];
    if (!data.close) under = id;
    screen.src = image.src;
    if (narrow.matches) place();
    screen.alt = `${data.title}. ${data.text}`;
    document.title = `${data.title} - RingMASTER demo`;
    hover.width = hover.width;
    controls.replaceChildren(...plots(id), ...buttons(data));
    if (focused && before !== id) ([...controls.children].find(b => b.getAttribute('aria-label') === focused) || controls.querySelector('button'))?.focus({ preventScroll: true });
    stage.setAttribute('aria-busy', 'false');
    if (narrow.matches && before && before !== id) {
      // On a phone the window is taller than the screen: bring what just opened into view.
      const top = stage.getBoundingClientRect().top + scrollY;
      if (data.panel) scrollTo({ top: top + data.panel[1] / size().height * stage.offsetHeight - 12 });
      else if (id.split('-')[0] !== before.split('-')[0]) scrollTo({ top: Math.min(scrollY, top) });
      else if (data.inspector) setTimeout(() => {
        // The guest's details lie under the list. A quick second tap still opens the guest, so this waits for it.
        const y = top + data.inspector / size().height * stage.offsetHeight - 12;
        if (turn === shown && y > scrollY + innerHeight * .6) scrollTo({ top: y, behavior: matchMedia('(prefers-reduced-motion: reduce)').matches ? 'auto' : 'smooth' });
      }, DOUBLE_CLICK);
    }
  }
  // Closing a dialog or large chart goes back to the screen it was opened from.
  const back = data => demo.shapes[shape].screens[under] ? under : data.close;
  function buttons(data) {
    const made = [];
    if (data.close) {
      // Outside an open dialog or chart, a click closes it, as in the app.
      const away = button('Close', () => go(back(data)));
      away.tabIndex = -1;
      at(away, [0, 0, size().width, size().height]);
      made.push(away);
      const inside = document.createElement('div');
      inside.className = 'inside';
      at(inside, data.panel);
      made.push(inside);
    }
    for (const l of data.links) {
      const nextLook = data.looks?.[look]?.[l.label];
      const same = l.to === name && !nextLook;
      const b = button(l.label, () => {
        const twice = last.id === l.label && performance.now() - last.at < DOUBLE_CLICK;
        last = { id: l.label, at: performance.now() };
        if (nextLook) go(name, nextLook);
        else if (twice && l.twice) go(l.twice);
        else if (l.to && !same) go(l.to === data.close ? back(data) : l.to);
        else if (!l.to) say('Not part of this demo. It works in the app.');
      });
      if (!l.to && !nextLook) { b.classList.add('still'); b.setAttribute('aria-disabled', 'true'); b.tabIndex = -1; }
      const fetchNext = () => { const url = nextLook ? file(name, nextLook) : l.to && file(l.to); if (url) load(url).catch(() => {}); };
      b.addEventListener('pointerenter', fetchNext);
      b.addEventListener('focus', fetchNext);
      at(b, l.at);
      made.push(b);
    }
    return made;
  }
  function button(label, click) {
    const b = document.createElement('button');
    b.type = 'button';
    b.setAttribute('aria-label', label);
    b.addEventListener('click', click);
    return b;
  }
  // Charts: the crosshair and its readings, moment by moment.
  const tracks = new Map();
  function track(id) {
    const base = `screens/${shape}/${id}.${look}.hover`;
    if (!tracks.has(base)) tracks.set(base, Promise.all([load(base + '.webp'), fetch(base + '.json').then(r => r.json())]));
    return tracks.get(base);
  }
  function plots(id) {
    return (demo.shapes[shape].hover[id] || []).map(area => {
      const plot = document.createElement('div');
      plot.className = 'plot';
      at(plot, area);
      let wanted = -1;
      const draw = async e => {
        const box = plot.getBoundingClientRect(), mine = shown;
        const part = Math.min(1, Math.max(0, (e.clientX - box.left) / box.width));
        wanted = part;
        const [tiles, frames] = await track(id);
        if (wanted !== part || mine !== shown) return;
        const frame = frames[Math.round(part * (frames.length - 1))], { width, height } = size();
        hover.width = width * 2; hover.height = height * 2;
        const pen = hover.getContext('2d');
        for (let i = 0; i < frame.length; i += 3) {
          pen.drawImage(tiles, frame[i] % ATLAS * TILE, Math.floor(frame[i] / ATLAS) * TILE, TILE, TILE, frame[i + 1] * TILE, frame[i + 2] * TILE, TILE, TILE);
        }
      };
      plot.addEventListener('pointermove', draw);
      plot.addEventListener('pointerdown', draw);
      plot.addEventListener('pointerleave', () => { wanted = -1; hover.width = hover.width; });
      return plot;
    });
  }
  function fitShape() {
    const next = narrow.matches && demo.shapes.narrow ? 'narrow' : 'wide';
    if (next !== shape) { shape = next; place(); read(); } else place();
  }
  lookBox.addEventListener('change', () => go(name, lookBox.value));
  $('hints').addEventListener('click', e => {
    const on = stage.classList.toggle('hints');
    e.currentTarget.setAttribute('aria-pressed', on);
  });
  addEventListener('keydown', e => {
    const data = demo.shapes[shape].screens[name];
    if (e.key === 'Escape' && data?.close) go(back(data));
  });
  addEventListener('hashchange', read);
  addEventListener('resize', fitShape);
  fitShape();
})().catch(() => { document.getElementById('note').textContent = 'The demo could not be loaded.'; document.getElementById('note').classList.add('on'); });
