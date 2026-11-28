/* Hosted tldraw enhancement. No SDK, document copy, custom records, or shape updates.
 * Width is nominal canvas px: tldraw's pressure renderer varies its outline and
 * its highlight renderer adds a 1px freehand floor. Presets use native brushes.
 */
(() => {
  'use strict';
  if (typeof window === 'undefined' || typeof document === 'undefined' ||
      location.protocol !== 'https:' || location.port !== '' || location.hostname !== 'www.tldraw.com' && location.hostname !== 'tldraw.com' ||
      window.top !== window || window.__tldrawNativePens) return;
  const PRESETS = [
    { id: 'pen', icon: '<svg aria-hidden="true" viewBox="0 0 40 24"><path d="M3 18Q10 5 14 7C19 10 13 23 22 14S31 8 36 10" fill="none" stroke="currentColor" stroke-width="2.4" stroke-linecap="round"/></svg>', name: 'Pen', width: .25, dash: 'draw', opacity: 1 },
    { id: 'monoline', icon: '<svg aria-hidden="true" viewBox="0 0 40 24"><path d="M3 16C11 16 11 7 19 7S27 18 36 10" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round"/></svg>', name: 'Monoline', width: 1.5, color: 'blue', dash: 'solid', opacity: 1 },
    { id: 'highlighter', icon: '<svg aria-hidden="true" viewBox="0 0 40 24"><path d="M3 13L35 5 34 14 2 22Z" fill="currentColor" opacity=".8"/></svg>', name: 'Highlighter', width: 9, color: 'yellow', opacity: 1 },
    { id: 'pencil', icon: '<svg aria-hidden="true" viewBox="0 0 40 24"><path d="M3 18L14 7 10 17 22 7 17 18 32 7 26 16 37 10" fill="none" stroke="currentColor" stroke-width="1.4" stroke-linecap="round" stroke-linejoin="round"/></svg>', name: 'Pencil', width: 2, color: 'grey', dash: 'draw', opacity: .55 },
    { id: 'fountain', icon: '<svg aria-hidden="true" viewBox="0 0 40 24"><path d="M2 20Q12 3 16 5C21 7 14 18 19 17C24 16 28 3 32 6Q34 8 37 9C32 10 32 7 31 8C27 11 24 21 18 21C11 21 16 9 14 9Q12 8 2 20Z" fill="currentColor"/></svg>', name: 'Fountain', width: 4, color: 'violet', dash: 'draw', opacity: 1 },
  ];
  const STORAGE = 'tldraw-native-pens-v1';
  const state = Object.fromEntries(PRESETS.map(p => [p.id, { width: p.width, color: p.color || null }]));
  let active = 'pen', editor, disposeHandler, root, shadow, timer, lastTool, disposed = false;
  let suppressed = new Map(), lastColor, generation = 0, rendered = '';
  // Closed is the default: the only persistent chrome is a small tab on the native tool.
  let open = false, press = null, lastPress = 0, returnFocus = null;
  const TOOL_BUTTON = /^tools\.(?:more\.)?(draw|highlight)$/;
  const NAV_KEYS = new Set(['ArrowUp', 'ArrowDown', 'ArrowLeft', 'ArrowRight', 'Home', 'End', 'PageUp', 'PageDown', ' ', 'Enter', 'Tab']);
  const LOG_RANGE = Math.log(12 / .01);
  function toSlider(width) { return Math.log(width / .01) / LOG_RANGE; }
  function fromSlider(position) { return Number((.01 * Math.exp(position * LOG_RANGE)).toPrecision(3)); }
  try {
    const saved = JSON.parse(localStorage.getItem(STORAGE) || '{}');
    for (const p of PRESETS) {
      const value = saved[p.id];
      if (!value) continue;
      if (Number.isFinite(value.width) && value.width >= .01 && value.width <= 12) state[p.id].width = value.width;
      if (typeof value.color === 'string' && /^[a-z-]{1,30}$/.test(value.color)) state[p.id].color = value.color;
    }
  } catch (_) { /* Private browsing and denied storage retain session recall. */ }
  function save() { try { localStorage.setItem(STORAGE, JSON.stringify(state)); } catch (_) {} }
  function preset() { return PRESETS.find(p => p.id === active); }
  function styleProp(type, key) {
    const props = editor.styleProps && editor.styleProps[type];
    if (!props || typeof props.entries !== 'function') return null;
    for (const [style, prop] of props.entries()) if (prop === key && style && typeof style.id === 'string') return style;
    return null;
  }
  function color() {
    const prop = styleProp('draw', 'color');
    return prop ? editor.getStyleForNextShape(prop) : null;
  }
  function rememberColor() {
    const value = color();
    if (typeof value === 'string' && value !== lastColor) {
      state[active].color = value; lastColor = value; save();
    }
  }
  function readonly() { return editor.getIsReadonly(); }
  function supported(e) {
    return e && ['getCurrentToolId', 'getInstanceState', 'getIsReadonly', 'getShapeUtil',
      'getStyleForNextShape', 'setStyleForNextShapes', 'setCurrentTool', 'isIn', 'getShape'].every(k => typeof e[k] === 'function') &&
      e.sideEffects && typeof e.sideEffects.registerBeforeCreateHandler === 'function' &&
      e.styleProps && e.styleProps.draw && e.styleProps.highlight &&
      typeof e.getCurrentTheme === 'function' && typeof e.getColorMode === 'function';
  }
  // Resolve exactly the host's display values, including current theme/custom overrides.
  // Unknown older renderers fail closed rather than guessing schema or width constants.
  function display(shape) {
    const util = editor.getShapeUtil(shape);
    const options = util.options;
    if (!options || typeof options.getDefaultDisplayValues !== 'function' ||
        typeof options.getCustomDisplayValues !== 'function') throw Error('Unsupported brush renderer');
    const args = [editor, shape, editor.getCurrentTheme(), editor.getColorMode()];
    return { ...options.getDefaultDisplayValues(...args), ...options.getCustomDisplayValues(...args) };
  }
  function canRender() {
    for (const type of ['draw', 'highlight']) {
      const util = editor.getShapeUtil(type);
      if (!util || !util.getDefaultProps) return false;
      const props = util.getDefaultProps();
      if (!('scale' in props) || !('scaleX' in props) || !('scaleY' in props)) return false;
      const values = display({ id: 'shape:native-brush-capability', type, props });
      if (!Number.isFinite(values.strokeWidth) || values.strokeWidth <= 0) return false;
    }
    return !!styleProp('draw', 'color');
  }
  function beforeCreate(shape, source) {
    try {
      const tool = editor.getCurrentToolId();
      const expected = active === 'highlighter' ? 'highlight' : 'draw';
      // Source is checked as well as tool state: remote collaboration, paste, imports,
      // redo, completed strokes and programmatic creations at idle pass untouched.
      if (source !== 'user' || readonly() || tool !== expected || shape.type !== expected ||
          !editor.isIn(expected + '.drawing') || shape.props.isComplete !== false ||
          editor.getShape(shape.id)) return shape;
      const p = preset(), values = display(shape);
      if (!Number.isFinite(values.strokeWidth) || values.strokeWidth <= 0) return shape;
      const base = values.strokeWidth + (expected === 'draw' ? 1 : 0);
      const props = { ...shape.props, scale: state[active].width / base };
      if (expected === 'draw') {
        props.dash = p.dash; props.fill = 'none';
        // Fountain uses tldraw's native real-pressure branch; mouse input retains
        // constant pressure. No fabricated points and no claim of calligraphy nibs.
        if (active === 'fountain') props.isPen = true;
      }
      return { ...shape, opacity: shape.opacity * p.opacity, props };
    } catch (_) { return shape; }
  }
  function drawable() {
    return !!editor && !readonly() && ['draw', 'highlight'].includes(editor.getCurrentToolId());
  }
  function choose(id) {
    if (!drawable()) return;
    rememberColor(); active = id;
    editor.setCurrentTool(id === 'highlighter' ? 'highlight' : 'draw');
    lastTool = editor.getCurrentToolId();
    const prop = styleProp(lastTool, 'color'), remembered = state[id].color;
    if (prop && remembered && (!prop.values || prop.values.includes(remembered))) {
      editor.setStyleForNextShapes(prop, remembered, { history: 'ignore' });
    }
    lastColor = color(); render();
  }
  function formatWidth(width) { return width + ' px'; }
  function setWidth(position) {
    if (!drawable()) return;
    const value = fromSlider(Math.max(0, Math.min(1, position)));
    if (Number.isFinite(value) && value >= .01 && value <= 12) { state[active].width = value; save(); render(); }
  }
  function setOpen(next, keyboard) {
    if (!root) return;
    next = !!next && drawable();
    if (open === next) return;
    const focusInside = !!shadow.activeElement;
    open = next; rendered = ''; render();
    if (open) {
      if (keyboard) shadow.querySelector('[role=radio][aria-checked=true]')?.focus();
      return;
    }
    // Hand focus back so host shortcuts keep working: the opener for keyboard
    // users, otherwise the editor itself. Pointer closes on the canvas need nothing.
    if (!focusInside) return;
    const target = returnFocus;
    returnFocus = null;
    shadow.activeElement?.blur();
    // The host may have re-rendered its toolbar, so find the current tool's button again.
    const tool = target === 'tool' && document.querySelector(`[data-testid="tools.${editor.getCurrentToolId()}"]`);
    if (keyboard && target === 'trigger') shadow.querySelector('.trigger').focus();
    else if (keyboard && tool && tool.getClientRects().length) tool.focus();
    else try { editor.focus?.(); } catch (_) {}
  }
  function toolButton(target) {
    const node = target instanceof Element ? target.closest('[data-testid^="tools."]') : null;
    const match = node && TOOL_BUTTON.exec(node.getAttribute('data-testid'));
    return match ? { node, tool: match[1] } : null;
  }
  function insideRoot(event) { return !!root && event.composedPath().includes(root); }
  // Window capture runs before the host's React handlers, so the tool read here is
  // the tool from before this gesture. Nothing is prevented: the host still sees it.
  function onPointerDown(event) {
    if (!editor) return;
    const hit = toolButton(event.target);
    press = hit ? { node: hit.node, tool: editor.getCurrentToolId(), id: event.pointerId, x: event.clientX, y: event.clientY } : null;
    if (hit) lastPress = Date.now();
    if (open && !insideRoot(event) && event.target instanceof Element && event.target.closest('.tl-canvas')) setOpen(false, false);
  }
  function onPointerUp(event) {
    const start = press; press = null;
    if (!start || !editor || event.pointerId !== start.id) return;
    const hit = toolButton(event.target);
    if (!hit || hit.node !== start.node || Math.hypot(event.clientX - start.x, event.clientY - start.y) > 12) return;
    // Re-tapping the already selected Draw/Highlight tool toggles the pens.
    if (hit.tool === start.tool && drawable()) { returnFocus = null; setOpen(!open, false); }
  }
  function onClick(event) {
    // Keyboard and assistive activation arrive as a click without a pointer press.
    // A pointer click right after a press was already handled on pointerup.
    if (!editor || event.detail !== 0 && Date.now() - lastPress < 1000) return;
    const hit = toolButton(event.target);
    if (!hit || hit.tool !== editor.getCurrentToolId() || !drawable()) return;
    if (!open) returnFocus = 'tool';
    setOpen(!open, true);
  }
  function onKeyDown(event) {
    if (!open || event.key !== 'Escape') return;
    const inside = insideRoot(event);
    if (!inside && event.target instanceof Element && event.target.closest('input, textarea, [contenteditable="true"]')) return;
    setOpen(false, true);
    if (inside) { event.preventDefault(); event.stopPropagation(); }
  }
  function onResize() { rendered = ''; render(); }
  function sampleFor(p) {
    const type = p.id === 'highlighter' ? 'highlight' : 'draw';
    const props = editor.getShapeUtil(type).getDefaultProps();
    return display({ id: 'shape:native-brush-swatch', type, props: { ...props, color: state[p.id].color || props.color } }).strokeColor || 'currentColor';
  }
  function mount() {
    root = document.createElement('div'); root.id = 'tldraw-native-pens';
    root.style.cssText = 'position:fixed;inset:0;z-index:300;pointer-events:none';
    shadow = root.attachShadow({ mode: 'open' });
    shadow.innerHTML = `<style>
      :host{--surface:#fff;--ink:#1d1d1f;--muted:#6b6e75;--edge:#dcdde0;--focus:#2f6fd6;--row:36px;color:var(--ink);font:13px/1.25 -apple-system,BlinkMacSystemFont,"Segoe UI",sans-serif;-webkit-tap-highlight-color:transparent}
      :host([data-theme="dark"]){--surface:#2c2d31;--ink:#f2f2f3;--muted:#a9acb3;--edge:#45474d;--focus:#8ab8ff}
      @media(pointer:coarse){:host{--row:44px}}
      *{box-sizing:border-box}
      button{appearance:none;font:inherit;color:inherit;background:transparent;border:0;margin:0;padding:0;cursor:pointer}
      :focus-visible{outline:2px solid var(--focus);outline-offset:-2px}
      .trigger{position:absolute;pointer-events:auto;width:44px;height:24px;display:flex;align-items:flex-end;justify-content:center;padding-bottom:2px}
      .tab{width:30px;height:13px;display:grid;place-items:center;border-radius:7px;background:var(--surface);border:1px solid var(--edge);color:var(--muted);box-shadow:0 1px 2px #0000001a}
      .tab svg{width:10px;height:6px;transition:transform .12s ease-out}
      .trigger[aria-expanded=true] .tab{color:var(--ink)}
      .trigger[aria-expanded=true] .tab svg{transform:rotate(180deg)}
      @media(hover:hover){.trigger:hover .tab{color:var(--ink)}}
      .trigger:focus-visible{outline:0}.trigger:focus-visible .tab{outline:2px solid var(--focus);outline-offset:1px}
      .panel{position:absolute;pointer-events:auto;width:min(248px,calc(100vw - 16px));display:flex;flex-direction:column;padding:4px;overflow:auto;overscroll-behavior:contain;background:var(--surface);border:1px solid var(--edge);border-radius:12px;box-shadow:0 4px 16px #00000024,0 1px 3px #0000001a}
      .panel[hidden]{display:none}
      .head{display:flex;align-items:center;justify-content:space-between;height:32px;padding:0 0 0 8px;color:var(--muted);font-size:12px;font-weight:500}
      .close{width:32px;height:32px;display:grid;place-items:center;border-radius:8px;color:var(--muted)}
      @media(pointer:coarse){.close{width:44px;height:44px;margin:-6px -4px -6px 0}}
      .close svg{width:12px;height:12px}
      .list{display:flex;flex-direction:column}
      .pen{display:grid;grid-template-columns:40px 1fr auto 16px;align-items:center;gap:8px;height:var(--row);padding:0 8px 0 4px;border-radius:8px;text-align:left}
      .sample{display:grid;place-items:center;color:var(--swatch,currentColor)}
      .sample svg{width:34px;height:20px}
      .name{white-space:nowrap;overflow:hidden;text-overflow:ellipsis}
      .size{color:var(--muted);font-size:11px;font-variant-numeric:tabular-nums}
      .check{width:12px;height:12px;color:var(--focus);visibility:hidden}
      .pen[aria-checked=true]{background:color-mix(in srgb,var(--ink) 7%,transparent);font-weight:500}
      .pen[aria-checked=true] .check{visibility:visible}
      @media(hover:hover){.pen[aria-checked=false]:hover,.close:hover{background:color-mix(in srgb,var(--ink) 5%,transparent)}}
      .width{display:grid;grid-template-columns:auto 1fr 52px;align-items:center;gap:10px;height:var(--row);margin-top:4px;padding:0 8px;border-top:1px solid var(--edge)}
      .width label{color:var(--muted);font-size:12px}
      output{text-align:right;font-variant-numeric:tabular-nums;font-size:12px}
      input{width:100%;min-width:0;height:var(--row);margin:0;padding:0;accent-color:var(--focus);cursor:pointer;background:transparent}
      input:focus-visible{outline-offset:-8px;border-radius:12px}
      @media(prefers-reduced-motion:reduce){.tab svg{transition:none}}
    </style>
    <button class="trigger" type="button" aria-expanded="false" aria-controls="pens" aria-label="Pens and width" title="Pens and width (or tap the selected tool again)"><span class="tab"><svg aria-hidden="true" viewBox="0 0 10 6"><path d="M1 5 5 1 9 5" fill="none" stroke="currentColor" stroke-width="1.6" stroke-linecap="round" stroke-linejoin="round"/></svg></span></button>
    <div class="panel" id="pens" role="dialog" aria-labelledby="pens-title" hidden>
      <div class="head"><span id="pens-title">Pens</span><button class="close" type="button" aria-label="Close pens"><svg aria-hidden="true" viewBox="0 0 12 12"><path d="M2 2 10 10M10 2 2 10" stroke="currentColor" stroke-width="1.6" stroke-linecap="round"/></svg></button></div>
      <div class="list" role="radiogroup" aria-labelledby="pens-title"></div>
      <div class="width"><label for="native-pen-width">Width</label>
        <input id="native-pen-width" type="range" min="0" max="1" step="0.0001">
        <output for="native-pen-width" aria-hidden="true"></output></div>
    </div>`;
    const list = shadow.querySelector('.list');
    PRESETS.forEach((p, index) => {
      const button = document.createElement('button'); button.type = 'button'; button.className = 'pen';
      button.dataset.pen = p.id; button.setAttribute('role', 'radio');
      if (p.id === 'pencil') button.title = 'Native draw with softer opacity';
      if (p.id === 'fountain') button.title = 'Native pressure pen; stylus pressure recommended';
      button.innerHTML = `<span class="sample" style="opacity:${p.opacity}">${p.icon}</span><span class="name">${p.name}</span><span class="size"></span>` +
        '<svg class="check" aria-hidden="true" viewBox="0 0 12 12"><path d="M2 6.5 5 9.5 10 3" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round"/></svg>';
      button.addEventListener('click', () => choose(p.id));
      button.addEventListener('keydown', event => {
        const step = { ArrowDown: 1, ArrowRight: 1, ArrowUp: -1, ArrowLeft: -1 }[event.key];
        let next = step ? (index + step + PRESETS.length) % PRESETS.length : event.key === 'Home' ? 0 : event.key === 'End' ? PRESETS.length - 1 : -1;
        if (next < 0) return;
        event.preventDefault(); choose(PRESETS[next].id); list.children[next].focus();
      });
      list.appendChild(button);
    });
    const trigger = shadow.querySelector('.trigger');
    trigger.addEventListener('click', event => {
      if (!open) returnFocus = event.detail === 0 ? 'trigger' : null;
      setOpen(!open, event.detail === 0);
    });
    shadow.querySelector('.close').addEventListener('click', event => {
      if (event.detail === 0 && !returnFocus) returnFocus = 'trigger';
      setOpen(false, event.detail === 0);
    });
    const input = shadow.querySelector('input');
    input.addEventListener('input', () => setWidth(Number(input.value)));
    input.addEventListener('keydown', event => {
      // The drag resolution is fine; keys move in perceptible log steps instead.
      const big = event.shiftKey ? 5 : 1;
      const delta = { ArrowRight: .01 * big, ArrowUp: .01 * big, ArrowLeft: -.01 * big, ArrowDown: -.01 * big, PageUp: .1, PageDown: -.1 }[event.key];
      const target = delta !== undefined ? toSlider(state[active].width) + delta : event.key === 'Home' ? 0 : event.key === 'End' ? 1 : null;
      if (target === null) return;
      event.preventDefault(); setWidth(target);
    });
    // Navigation keys inside the pens belong to the pens, not to canvas shortcuts.
    // Other keys (tool letters, undo) still reach the host.
    for (const type of ['keydown', 'keyup']) {
      root.addEventListener(type, event => { if (NAV_KEYS.has(event.key)) event.stopPropagation(); });
    }
    document.body.appendChild(root);
    window.addEventListener('pointerdown', onPointerDown, true);
    window.addEventListener('pointerup', onPointerUp, true);
    window.addEventListener('pointercancel', onPointerUp, true);
    window.addEventListener('click', onClick, true);
    window.addEventListener('keydown', onKeyDown, true);
    window.addEventListener('resize', onResize);
  }
  function restoreSizes() {
    for (const [node, value] of suppressed) {
      if (value.hidden === null) node.removeAttribute('hidden'); else node.setAttribute('hidden', value.hidden);
      if (value.display) node.style.setProperty('display', value.display, value.priority);
      else node.style.removeProperty('display');
    }
    suppressed.clear();
  }
  function visibleRect(selector) {
    for (const node of document.querySelectorAll(selector)) {
      const rect = node.getBoundingClientRect();
      if (rect.width > 0 && rect.height > 0) return rect;
    }
    return null;
  }
  function render() {
    if (!root) return;
    const visible = drawable();
    root.hidden = !visible;
    if (!visible) {
      restoreSizes(); rendered = '';
      if (open) setOpen(false, false);
      shadow.querySelector('.panel').hidden = true;
      shadow.querySelector('.trigger').setAttribute('aria-expanded', 'false');
      return;
    }
    // Each preset owns its width, dash and fill. Preserve the
    // host palette and the rest of its toolbar; selected shapes are never styled.
    for (const node of document.querySelectorAll('[data-testid="style.size"], [data-testid="style.fill"], [data-testid="style.dash"]')) {
      if (!suppressed.has(node)) {
        suppressed.set(node, { hidden: node.getAttribute('hidden'), display: node.style.getPropertyValue('display'), priority: node.style.getPropertyPriority('display') });
        node.setAttribute('hidden', ''); node.style.setProperty('display', 'none', 'important');
      }
    }
    const tool = editor.getCurrentToolId();
    // Anchor to the visible native tool; fall back to the toolbar, then the bottom edge.
    const tools = visibleRect('.tlui-main-toolbar__tools');
    const anchor = visibleRect(`[data-testid="tools.${tool}"]`) || tools;
    const x = anchor ? anchor.left + anchor.width / 2 : innerWidth / 2;
    let top = Math.min(anchor ? anchor.top : innerHeight - 60, tools ? tools.top : Infinity);
    const actions = visibleRect('.tlui-main-toolbar__extras__controls');
    if (actions && actions.left <= x && actions.right >= x) top = Math.min(top, actions.top);
    const triggerTop = Math.max(8, top - 25);
    const panel = shadow.querySelector('.panel');
    const theme = editor.getColorMode();
    const signature = [open, active, JSON.stringify(state), theme, color(), innerWidth, innerHeight, Math.round(x), Math.round(triggerTop)].join('|');
    if (rendered === signature) return;
    rendered = signature;
    root.dataset.theme = theme;
    const container = editor.getContainer?.();
    if (container) {
      const computed = getComputedStyle(container);
      for (const [local, host] of [['surface', 'panel'], ['ink', 'text-1'], ['muted', 'text-2'], ['edge', 'divider'], ['focus', 'selected']]) {
        const value = computed.getPropertyValue('--tl-color-' + host).trim();
        if (value) root.style.setProperty('--' + local, value); else root.style.removeProperty('--' + local);
      }
    }
    const trigger = shadow.querySelector('.trigger');
    trigger.style.left = Math.max(8, Math.min(x - 22, innerWidth - 52)) + 'px';
    trigger.style.top = triggerTop + 'px';
    trigger.setAttribute('aria-expanded', String(open));
    panel.hidden = !open;
    if (!open) return;
    const half = panel.offsetWidth / 2;
    panel.style.left = Math.max(8, Math.min(x - half, innerWidth - 2 * half - 8)) + 'px';
    panel.style.bottom = (innerHeight - triggerTop + 2) + 'px';
    panel.style.maxHeight = Math.max(120, triggerTop - 10) + 'px';
    const width = state[active].width;
    const input = shadow.querySelector('input');
    input.value = String(toSlider(width));
    input.setAttribute('aria-valuetext', width + ' canvas pixels');
    input.setAttribute('aria-label', preset().name + ' width');
    shadow.querySelector('output').textContent = formatWidth(width);
    for (const button of shadow.querySelectorAll('.pen')) {
      const p = PRESETS.find(item => item.id === button.dataset.pen);
      const selected = p.id === active;
      button.setAttribute('aria-checked', String(selected));
      button.tabIndex = selected ? 0 : -1;
      button.style.setProperty('--swatch', sampleFor(p));
      button.querySelector('.size').textContent = formatWidth(state[p.id].width);
    }
  }
  function detach() {
    if (disposeHandler) disposeHandler(); disposeHandler = null;
    window.removeEventListener('pointerdown', onPointerDown, true);
    window.removeEventListener('pointerup', onPointerUp, true);
    window.removeEventListener('pointercancel', onPointerUp, true);
    window.removeEventListener('click', onClick, true);
    window.removeEventListener('keydown', onKeyDown, true);
    window.removeEventListener('resize', onResize);
    restoreSizes(); if (root) root.remove(); root = null; shadow = null; editor = null; lastTool = null; lastColor = null; rendered = '';
    open = false; press = null; returnFocus = null;
  }
  function tick() {
    if (disposed) return;
    try {
      if (editor && window.editor !== editor) detach();
      if (!editor && supported(window.editor)) {
        editor = window.editor;
        if (!canRender()) { editor = null; return; }
        disposeHandler = editor.sideEffects.registerBeforeCreateHandler('shape', beforeCreate);
        mount(); generation++;
      }
      if (!editor) return;
      const tool = editor.getCurrentToolId();
      if (tool !== lastTool) {
        if (tool === 'highlight') active = 'highlighter';
        else if (tool === 'draw' && active === 'highlighter') active = 'pen';
        if (['draw', 'highlight'].includes(tool) && !readonly()) {
          const prop = styleProp(tool, 'color'), remembered = state[active].color;
          if (prop && remembered && (!prop.values || prop.values.includes(remembered))) {
            editor.setStyleForNextShapes(prop, remembered, { history: 'ignore' });
          }
        }
        lastTool = tool; lastColor = null;
        if (open) setOpen(false, false);
      }
      if (['draw', 'highlight'].includes(tool) && !readonly()) rememberColor();
      render();
    } catch (_) { detach(); }
  }
  window.__tldrawNativePens = Object.freeze({
    version: 1,
    dispose() { disposed = true; clearInterval(timer); detach(); window.removeEventListener('pagehide', onPageHide); window.removeEventListener('pageshow', onPageShow); delete window.__tldrawNativePens; },
    get status() { return { attached: !!editor, active, generation }; },
  });
  function onPageHide(event) {
    if (event.persisted) { clearInterval(timer); detach(); }
    else window.__tldrawNativePens?.dispose();
  }
  function onPageShow(event) {
    if (event.persisted && !disposed) { clearInterval(timer); timer = setInterval(tick, 250); tick(); }
  }
  timer = setInterval(tick, 250); tick();
  window.addEventListener('pagehide', onPageHide);
  window.addEventListener('pageshow', onPageShow);
})();
