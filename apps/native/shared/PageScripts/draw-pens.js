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
  function choose(id) {
    if (!editor || readonly() || !['draw', 'highlight'].includes(editor.getCurrentToolId())) return;
    rememberColor(); active = id;
    editor.setCurrentTool(id === 'highlighter' ? 'highlight' : 'draw');
    lastTool = editor.getCurrentToolId();
    const prop = styleProp(lastTool, 'color'), remembered = state[id].color;
    if (prop && remembered && (!prop.values || prop.values.includes(remembered))) {
      editor.setStyleForNextShapes(prop, remembered, { history: 'ignore' });
    }
    lastColor = color(); render();
  }
  function mount() {
    root = document.createElement('div'); root.id = 'tldraw-native-pens';
    root.style.cssText = 'position:fixed;inset:0;z-index:300;pointer-events:none';
    shadow = root.attachShadow({ mode: 'open' });
    shadow.innerHTML = `<style>
      :host{--surface:#fff;--ink:#202125;--muted:#62656b;--edge:#dadbdd;--active:#e8f1ff;--focus:#2868c6;color:var(--ink);font:13px -apple-system,BlinkMacSystemFont,"Segoe UI",sans-serif}
      :host([data-theme="dark"]){--surface:#303136;--ink:#f3f3f4;--muted:#bec1c8;--edge:#4d4f56;--active:#334b68;--focus:#99c4ff}
      *{box-sizing:border-box}
      .tray{position:absolute;pointer-events:auto;left:50%;bottom:118px;transform:translateX(-50%);display:flex;align-items:center;gap:10px;padding:5px 12px 5px 5px;max-width:calc(100vw - 16px);background:var(--surface);border:1px solid var(--edge);border-radius:11px;box-shadow:0 2px 7px #0002}
      .rack{display:flex;gap:1px}
      button{position:relative;appearance:none;font:inherit;font-size:12px;color:inherit;background:transparent;border:0;border-radius:7px;min-width:59px;height:55px;padding:3px 6px;display:grid;justify-items:center;align-content:center;gap:2px;cursor:pointer}
      button svg{width:37px;height:22px;color:var(--swatch,currentColor)}
      button[aria-pressed=true]{background:var(--active);box-shadow:inset 0 -2px var(--focus);font-weight:600}
      @media(hover:hover){button:not([aria-pressed=true]):hover{background:color-mix(in srgb,var(--ink) 7%,transparent)}}
      button:active{transform:translateY(1px)}
      button:focus-visible,input:focus-visible{outline:2px solid var(--focus);outline-offset:1px}
      .width{width:184px;border-left:1px solid var(--edge);padding:0 0 0 13px}
      .heading{display:flex;align-items:center;gap:6px;font-size:12px;color:var(--muted)}
      output{margin-left:auto;color:var(--ink);font-variant-numeric:tabular-nums}
      .preview{width:35px;height:15px}
      input{width:100%;display:block;height:44px;padding:0;margin:0;accent-color:var(--focus);cursor:pointer}
      @media(max-width:560px){
        .tray{width:min(344px,calc(100vw - 16px));flex-direction:column;gap:0;padding:4px}
        .rack{width:100%}button{flex:1;min-width:0;font-size:11px;height:44px}
        .width{display:flex;align-items:center;gap:8px;width:100%;height:45px;border-left:0;border-top:1px solid var(--edge);padding:0 7px}
        .heading{flex:1;white-space:nowrap}.preview{display:none}input{width:52%}
      }
    </style><div class="tray"><div class="rack" role="group" aria-label="Pens"></div>
      <div class="width"><div class="heading"><label for="native-pen-width">Width</label>
        <svg class="preview" aria-hidden="true" viewBox="0 0 35 15"><path d="M2 10 Q10 2 17 8 T33 6" fill="none" stroke-linecap="round"/></svg>
        <output for="native-pen-width"></output></div>
        <input id="native-pen-width" type="range" min="0" max="1" step="0.0001" aria-label="Stroke width"></div></div>`;
    const rack = shadow.querySelector('.rack');
    for (const p of PRESETS) {
      const button = document.createElement('button'); button.type = 'button'; button.dataset.pen = p.id;
      button.setAttribute('aria-label', p.name); button.title = p.id === 'pencil' ? 'Native draw with softer opacity' : p.id === 'fountain' ? 'Native pressure pen; stylus pressure recommended' : p.name;
      button.innerHTML = p.icon + '<span>' + p.name + '</span>';
      button.addEventListener('click', () => choose(p.id)); rack.appendChild(button);
    }
    shadow.querySelector('input').addEventListener('input', event => {
      if (readonly()) return;
      const value = fromSlider(Number(event.target.value));
      if (Number.isFinite(value) && value >= .01 && value <= 12) { state[active].width = value; save(); render(); }
    });
    document.body.appendChild(root);
  }
  function restoreSizes() {
    for (const [node, value] of suppressed) {
      if (value.hidden === null) node.removeAttribute('hidden'); else node.setAttribute('hidden', value.hidden);
      if (value.display) node.style.setProperty('display', value.display, value.priority);
      else node.style.removeProperty('display');
    }
    suppressed.clear();
  }
  function render() {
    if (!root) return;
    const tool = editor.getCurrentToolId();
    const visible = !readonly() && ['draw', 'highlight'].includes(tool);
    root.hidden = !visible;
    if (!visible) { restoreSizes(); rendered = ''; return; }
    // Each preset owns its width, dash and fill. Preserve the
    // host palette and the rest of its toolbar; selected shapes are never styled.
    for (const node of document.querySelectorAll('[data-testid="style.size"], [data-testid="style.fill"], [data-testid="style.dash"]')) {
      if (!suppressed.has(node)) {
        suppressed.set(node, { hidden: node.getAttribute('hidden'), display: node.style.getPropertyValue('display'), priority: node.style.getPropertyPriority('display') });
        node.setAttribute('hidden', ''); node.style.setProperty('display', 'none', 'important');
      }
    }
    const width = state[active].width;
    root.dataset.theme = editor.getColorMode();
    const type = active === 'highlighter' ? 'highlight' : 'draw';
    const util = editor.getShapeUtil(type);
    const preview = display({ id: 'shape:native-brush-preview', type, props: { ...util.getDefaultProps(), color: color() || 'black' } });
    const toolbar = document.querySelector('.tlui-main-toolbar__tools');
    const tools = toolbar?.getBoundingClientRect();
    const actions = document.querySelector('.tlui-main-toolbar__extras__controls')?.getBoundingClientRect();
    const top = Math.min(tools?.top ?? innerHeight - 68, actions?.height ? actions.top : Infinity);
    const tray = shadow.querySelector('.tray');
    const half = tray.offsetWidth / 2;
    const center = tools ? tools.left + tools.width / 2 : innerWidth / 2;
    const left = Math.max(half + 8, Math.min(center, innerWidth - half - 8));
    const signature = [active, width, root.dataset.theme, preview.strokeColor, innerWidth, innerHeight, left, top].join('|');
    if (rendered === signature) return;
    rendered = signature;
    const container = editor.getContainer?.();
    if (container) {
      const theme = getComputedStyle(container);
      for (const [local, host] of [['surface', 'panel'], ['ink', 'text-1'], ['muted', 'text-2'], ['edge', 'divider'], ['focus', 'selected']]) {
        root.style.setProperty('--' + local, theme.getPropertyValue('--tl-color-' + host).trim());
      }
    }
    tray.style.left = left + 'px';
    tray.style.bottom = Math.max(8, innerHeight - top + 8) + 'px';
    const input = shadow.querySelector('input');
    input.value = String(toSlider(width));
    input.setAttribute('aria-valuetext', width + ' canvas pixels');
    shadow.querySelector('.preview path').setAttribute('stroke', preview.strokeColor || 'currentColor');
    shadow.querySelector('output').textContent = width + ' px';
    shadow.querySelector('.preview path').setAttribute('stroke-width', String(width));
    shadow.querySelector('.preview path').setAttribute('opacity', String(preset().opacity));
    for (const button of shadow.querySelectorAll('button')) {
      const id = button.dataset.pen;
      const selected = id === active;
      button.setAttribute('aria-pressed', String(selected));
      const brushType = id === 'highlighter' ? 'highlight' : 'draw';
      const props = editor.getShapeUtil(brushType).getDefaultProps();
      const swatch = display({ id: 'shape:native-brush-swatch', type: brushType, props: { ...props, color: state[id].color || props.color } });
      button.style.setProperty('--swatch', swatch.strokeColor || 'currentColor');
    }
  }
  function detach() {
    if (disposeHandler) disposeHandler(); disposeHandler = null;
    restoreSizes(); if (root) root.remove(); root = null; editor = null; lastTool = null; lastColor = null; rendered = '';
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
