/* Hosted tldraw enhancement. No SDK, document copy, custom records, or shape updates.
 * Width is nominal canvas px: tldraw's pressure renderer varies its outline and
 * its highlight renderer adds a 1px freehand floor. Presets use native brushes.
 * While Draw or Highlight is active the host's bottom toolbar is the only chrome;
 * re-tapping the selected tool opens one sheet that holds every drawing control.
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
  let suppressed = new Map(), swatches = new Map(), lastColor, generation = 0, rendered = '';
  // Closed is the default: at rest the only addition is a decorative cue on the native tool.
  let open = false, press = null, lastPress = 0, returnFocus = null;
  const TOOL_BUTTON = /^tools\.(?:more\.)?(draw|highlight)$/;
  const NAV_KEYS = new Set(['ArrowUp', 'ArrowDown', 'ArrowLeft', 'ArrowRight', 'Home', 'End', 'PageUp', 'PageDown', ' ', 'Enter', 'Tab']);
  // tldraw's own opacity steps; colors and fills come from the host's style values.
  const OPACITY = [.1, .25, .5, .75, 1];
  // Hosted chrome that would duplicate the sheet while drawing. The strip keeps its
  // layout (visibility, not display) so its overflow menu can still anchor to it.
  const SUPPRESS = [
    ['.tlui-style-panel__wrapper, [data-testid="mobile-styles.button"], [data-testid="style.size"], [data-testid="style.fill"], [data-testid="style.dash"]', 'display', 'none'],
    ['.tlui-main-toolbar__extras__controls', 'visibility', 'hidden'],
  ];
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
        props.dash = p.dash;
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
      if (keyboard) shadow.querySelector('.pens [aria-checked=true]')?.focus();
      return;
    }
    // Hand focus back so host shortcuts keep working: the native tool for keyboard
    // users, otherwise the editor itself. Pointer closes on the canvas need nothing.
    if (!focusInside) return;
    const target = returnFocus;
    returnFocus = null;
    shadow.activeElement?.blur();
    // The host may have re-rendered its toolbar, so find the current tool's button again.
    const tool = target === 'tool' && visibleNode(`[data-testid="tools.${editor.getCurrentToolId()}"]`);
    if (keyboard && tool) tool.focus();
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
    // Re-tapping the already selected Draw/Highlight tool is the one way in.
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
    if (inside && !returnFocus) returnFocus = 'tool';
    setOpen(false, true);
    if (inside) { event.preventDefault(); event.stopPropagation(); }
  }
  function onResize() { rendered = ''; render(); }
  // Resolved through the host renderer, so swatches match strokes in either theme.
  function swatch(type, value) {
    const key = [type, editor.getColorMode(), value].join('|');
    if (!swatches.has(key)) {
      const props = editor.getShapeUtil(type).getDefaultProps();
      swatches.set(key, display({ id: 'shape:native-brush-swatch', type, props: { ...props, color: value || props.color } }).strokeColor || 'currentColor');
    }
    return swatches.get(key);
  }
  function sampleFor(p) { return swatch(p.id === 'highlighter' ? 'highlight' : 'draw', state[p.id].color); }
  function label(value) { return value.charAt(0).toUpperCase() + value.slice(1).replace(/-/g, ' '); }
  function selection() { return typeof editor.getSelectedShapeIds === 'function' ? editor.getSelectedShapeIds() : []; }
  function mark(name) {
    if (typeof editor.markHistoryStoppingPoint === 'function') editor.markHistoryStoppingPoint(name);
    else if (typeof editor.mark === 'function') editor.mark(name);
  }
  function hostComment() { return visibleNode('.tlui-main-toolbar__extras__controls [data-testid$=".comment"]'); }
  function hostMore() { return visibleNode('[data-testid="actions-menu.button"]'); }
  // The host's own overflow menu, opened in place. Radix popovers toggle on click
  // and dropdowns on pointerdown, so the trigger receives both.
  function openMore() {
    const host = hostMore();
    if (!host) return;
    setOpen(false, false);
    host.dispatchEvent(new PointerEvent('pointerdown', { bubbles: true, cancelable: true, composed: true, button: 0, isPrimary: true, pointerType: 'mouse' }));
    host.click();
  }
  const ICON = d => `<svg aria-hidden="true" viewBox="0 0 16 16" fill="none" stroke="currentColor" stroke-width="1.5" stroke-linecap="round" stroke-linejoin="round">${d}</svg>`;
  const EDITS = [
    { id: 'undo', name: 'Undo', icon: ICON('<path d="M5.5 3 2.5 6l3 3"/><path d="M2.5 6H10a3.5 3.5 0 0 1 0 7H7"/>'),
      shown: () => typeof editor.undo === 'function', enabled: () => editor.getCanUndo?.() !== false, run: () => editor.undo() },
    { id: 'redo', name: 'Redo', icon: ICON('<path d="M10.5 3l3 3-3 3"/><path d="M13.5 6H6a3.5 3.5 0 0 0 0 7h3"/>'),
      shown: () => typeof editor.redo === 'function', enabled: () => editor.getCanRedo?.() !== false, run: () => editor.redo() },
    { id: 'delete', name: 'Delete selection', icon: ICON('<path d="M2.5 4.5h11M6.5 4.5V3h3v1.5M4 4.5l.7 8.5h6.6l.7-8.5"/>'),
      shown: () => typeof editor.deleteShapes === 'function' && selection().length > 0, enabled: () => true,
      run: () => { mark('delete shapes'); editor.deleteShapes(selection()); } },
    { id: 'duplicate', name: 'Duplicate selection', icon: ICON('<rect x="5.5" y="5.5" width="8" height="8" rx="1.5"/><path d="M10.5 3V2.5h-8v8H3"/>'),
      shown: () => typeof editor.duplicateShapes === 'function' && selection().length > 0, enabled: () => true,
      run: () => { mark('duplicate shapes'); editor.duplicateShapes(selection(), { x: 16, y: 16 }); } },
    { id: 'comment', name: 'Comment', icon: ICON('<path d="M2.5 3.5h11v7.5h-6l-3.5 3v-3H2.5z"/>'),
      shown: () => !!hostComment(), enabled: () => !hostComment()?.disabled,
      run: () => { const button = hostComment(); setOpen(false, false); button?.click(); } },
    { id: 'more', name: 'More actions', icon: ICON('<g fill="currentColor" stroke="none"><circle cx="3.5" cy="8" r="1.25"/><circle cx="8" cy="8" r="1.25"/><circle cx="12.5" cy="8" r="1.25"/></g>'),
      shown: () => !!hostMore(), enabled: () => true, run: openMore },
  ];
  // Arrow keys move and select within a radio group, as native radio buttons do.
  function radios(group) {
    group.addEventListener('keydown', event => {
      const items = [...group.querySelectorAll('[role=radio]:not([hidden])')];
      const index = items.indexOf(event.target), n = items.length;
      const step = { ArrowDown: 1, ArrowRight: 1, ArrowUp: -1, ArrowLeft: -1 }[event.key];
      const next = index < 0 ? -1 : step ? (index + step + n) % n : event.key === 'Home' ? 0 : event.key === 'End' ? n - 1 : -1;
      if (next < 0) return;
      event.preventDefault(); items[next].click(); items[next].focus();
    });
  }
  function radio(className, html, onSelect) {
    const button = document.createElement('button');
    button.type = 'button'; button.className = className; button.setAttribute('role', 'radio');
    button.innerHTML = html; button.addEventListener('click', onSelect);
    return button;
  }
  function check(group, isChecked) {
    const items = [...group.querySelectorAll('[role=radio]')];
    const any = items.some(isChecked);
    items.forEach((item, i) => {
      const on = isChecked(item);
      item.setAttribute('aria-checked', String(on));
      item.tabIndex = on || !any && i === 0 ? 0 : -1;
    });
  }
  function setColor(value) {
    if (!drawable()) return;
    const prop = styleProp(editor.getCurrentToolId(), 'color');
    if (!prop) return;
    editor.setStyleForNextShapes(prop, value, { history: 'ignore' });
    state[active].color = value; lastColor = value; save(); render();
  }
  function setOpacity(value) {
    if (!drawable() || typeof editor.setOpacityForNextShapes !== 'function') return;
    editor.setOpacityForNextShapes(value, { history: 'ignore' }); render();
  }
  function setFill(value) {
    const prop = styleProp('draw', 'fill');
    if (!drawable() || !prop) return;
    editor.setStyleForNextShapes(prop, value, { history: 'ignore' }); render();
  }
  function mount() {
    root = document.createElement('div'); root.id = 'tldraw-native-pens';
    root.style.cssText = 'position:fixed;inset:0;z-index:300;pointer-events:none';
    shadow = root.attachShadow({ mode: 'open' });
    shadow.innerHTML = `<style>
      :host{--surface:#fff;--ink:#1d1d1f;--muted:#6b6e75;--edge:#dcdde0;--focus:#2f6fd6;--hit:32px;--chip:28px;color:var(--ink);font:13px/1.25 -apple-system,BlinkMacSystemFont,"Segoe UI",sans-serif;-webkit-tap-highlight-color:transparent}
      :host([data-theme="dark"]){--surface:#2c2d31;--ink:#f2f2f3;--muted:#a9acb3;--edge:#45474d;--focus:#8ab8ff}
      @media(pointer:coarse){:host{--hit:44px;--chip:36px}}
      *{box-sizing:border-box}
      [hidden]{display:none!important}
      button{appearance:none;font:inherit;color:inherit;background:transparent;border:0;margin:0;padding:0;cursor:pointer}
      :focus-visible{outline:2px solid var(--focus);outline-offset:-2px}
      .cue{position:absolute;width:8px;height:5px;pointer-events:none;opacity:.55;transition:transform .14s ease-out}
      .cue svg{display:block;width:8px;height:5px}
      .cue.open{transform:rotate(180deg)}
      .sheet{position:absolute;pointer-events:auto;width:min(340px,calc(100vw - 16px));display:flex;flex-direction:column;padding:2px 6px 6px;overflow:auto;overscroll-behavior:contain;background:var(--surface);border:1px solid var(--edge);border-radius:12px;box-shadow:0 4px 16px #00000024,0 1px 3px #0000001a}
      .bar{display:flex;align-items:center;justify-content:space-between}
      .edits{display:flex}
      .icon{width:var(--hit);height:var(--hit);display:grid;place-items:center;border-radius:8px}
      .icon svg{width:16px;height:16px}
      .icon:disabled{opacity:.35;cursor:default}
      .close{color:var(--muted)}
      .close svg{width:12px;height:12px}
      .pens{display:grid;grid-template-columns:repeat(5,1fr);gap:2px;padding:4px 0 2px;border-top:1px solid var(--edge)}
      .pen{display:flex;flex-direction:column;align-items:center;gap:1px;min-width:0;padding:5px 0 4px;border-radius:8px}
      .sample{display:grid;place-items:center;color:var(--swatch,currentColor)}
      .sample svg{width:32px;height:19px}
      .pen .name{max-width:100%;overflow:hidden;text-overflow:ellipsis;white-space:nowrap;color:var(--muted);font-size:11px}
      .pen[aria-checked=true],.chip[aria-checked=true]{background:color-mix(in srgb,var(--ink) 8%,transparent)}
      .pen[aria-checked=true] .name,.chip[aria-checked=true]{color:var(--ink);font-weight:500}
      .row{display:grid;grid-template-columns:52px 1fr;align-items:center;gap:8px;min-height:var(--hit);padding:0 2px 0 4px}
      .row>span,.row>label{color:var(--muted);font-size:12px}
      .width{grid-template-columns:52px 1fr 52px}
      output{text-align:right;font-variant-numeric:tabular-nums;font-size:12px}
      input{width:100%;min-width:0;height:var(--hit);margin:0;padding:0;accent-color:var(--focus);cursor:pointer;background:transparent}
      input:focus-visible{outline-offset:-8px;border-radius:12px}
      .colors{display:grid;grid-template-columns:repeat(auto-fill,minmax(var(--hit),1fr));padding:2px 0;border-top:1px solid var(--edge)}
      .swatch{height:var(--hit);display:grid;place-items:center;border-radius:8px}
      .swatch span{width:18px;height:18px;border-radius:50%;background:var(--c);box-shadow:inset 0 0 0 1px color-mix(in srgb,var(--ink) 18%,transparent)}
      .swatch[aria-checked=true] span{box-shadow:0 0 0 2px var(--surface),0 0 0 3.5px var(--ink)}
      .seg{display:flex;gap:2px}.fill .seg{flex-wrap:wrap}.fill .chip{flex:1 0 auto;padding-inline:5px}
      .chip{flex:1;min-width:0;height:var(--chip);border-radius:7px;color:var(--muted);font-size:12px;font-variant-numeric:tabular-nums;white-space:nowrap}
      @media(hover:hover){.icon:not(:disabled):hover,.pen[aria-checked=false]:hover,.swatch:hover,.chip[aria-checked=false]:hover{background:color-mix(in srgb,var(--ink) 5%,transparent)}}
      @media(prefers-reduced-motion:reduce){.cue{transition:none}}
    </style>
    <div class="cue" aria-hidden="true"><svg viewBox="0 0 8 5"><path d="M1 4 4 1 7 4" fill="none" stroke="currentColor" stroke-width="1.5" stroke-linecap="round" stroke-linejoin="round"/></svg></div>
    <div class="sheet" id="pens" role="dialog" aria-label="Drawing controls" hidden>
      <div class="bar"><div class="edits" role="toolbar" aria-label="Edit"></div>
        <button class="icon close" type="button" aria-label="Close drawing controls"><svg aria-hidden="true" viewBox="0 0 12 12"><path d="M2 2 10 10M10 2 2 10" stroke="currentColor" stroke-width="1.6" stroke-linecap="round"/></svg></button></div>
      <div class="pens" role="radiogroup" aria-label="Pen"></div>
      <div class="row width"><label for="native-pen-width">Width</label>
        <input id="native-pen-width" type="range" min="0" max="1" step="0.0001">
        <output for="native-pen-width" aria-hidden="true"></output></div>
      <div class="colors" role="radiogroup" aria-label="Color"></div>
      <div class="row opacity"><span id="native-pen-opacity">Opacity</span><div class="seg" role="radiogroup" aria-labelledby="native-pen-opacity"></div></div>
      <div class="row fill"><span id="native-pen-fill">Fill</span><div class="seg" role="radiogroup" aria-labelledby="native-pen-fill"></div></div>
    </div>`;
    const edits = shadow.querySelector('.edits');
    for (const action of EDITS) {
      const button = document.createElement('button');
      button.type = 'button'; button.className = 'icon'; button.dataset.edit = action.id;
      button.setAttribute('aria-label', action.name); button.title = action.name; button.innerHTML = action.icon;
      button.addEventListener('click', () => { if (!drawable()) return; action.run(); rendered = ''; render(); });
      edits.appendChild(button);
    }
    const pens = shadow.querySelector('.pens');
    for (const p of PRESETS) {
      const button = radio('pen', `<span class="sample" style="opacity:${p.opacity}">${p.icon}</span><span class="name">${p.name}</span>`, () => choose(p.id));
      button.dataset.pen = p.id;
      if (p.id === 'pencil') button.title = 'Native draw with softer opacity';
      if (p.id === 'fountain') button.title = 'Native pressure pen; stylus pressure recommended';
      pens.appendChild(button);
    }
    // Every value the host exposes for the shared color and draw-fill styles.
    const colors = shadow.querySelector('.colors');
    for (const value of styleProp('draw', 'color').values || []) {
      const button = radio('swatch', '<span></span>', () => setColor(value));
      button.dataset.value = value; button.setAttribute('aria-label', label(value)); button.title = label(value);
      colors.appendChild(button);
    }
    colors.hidden = !colors.children.length;
    const opacity = shadow.querySelector('.opacity .seg');
    if (typeof editor.setOpacityForNextShapes === 'function') {
      for (const value of OPACITY) {
        const button = radio('chip', Math.round(value * 100) + '%', () => setOpacity(value));
        button.dataset.value = String(value); opacity.appendChild(button);
      }
    }
    const fill = shadow.querySelector('.fill .seg');
    for (const value of (styleProp('draw', 'fill') || {}).values || []) {
      const button = radio('chip', label(value), () => setFill(value));
      button.dataset.value = value; fill.appendChild(button);
    }
    for (const group of shadow.querySelectorAll('[role=radiogroup]')) radios(group);
    shadow.querySelector('.close').addEventListener('click', event => {
      if (event.detail === 0 && !returnFocus) returnFocus = 'tool';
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
    // Navigation keys inside the sheet belong to the sheet, not to canvas shortcuts.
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
  // Inline styles only, restored exactly; nothing in the host's React tree is moved.
  function suppress() {
    for (const node of suppressed.keys()) if (!node.isConnected) suppressed.delete(node);
    for (const [selector, prop, value] of SUPPRESS) {
      for (const node of document.querySelectorAll(selector)) {
        if (suppressed.has(node)) continue;
        suppressed.set(node, { prop, value: node.style.getPropertyValue(prop), priority: node.style.getPropertyPriority(prop) });
        node.style.setProperty(prop, value, 'important');
      }
    }
  }
  function restoreSuppressed() {
    for (const [node, saved] of suppressed) {
      if (saved.value) node.style.setProperty(saved.prop, saved.value, saved.priority);
      else node.style.removeProperty(saved.prop);
    }
    suppressed.clear();
  }
  function visibleNode(selector) {
    for (const node of document.querySelectorAll(selector)) if (node.getClientRects().length) return node;
    return null;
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
      restoreSuppressed(); rendered = '';
      if (open) setOpen(false, false);
      shadow.querySelector('.sheet').hidden = true;
      return;
    }
    suppress();
    const tool = editor.getCurrentToolId();
    const button = visibleNode(`[data-testid="tools.${tool}"]`);
    const cue = button && button.getBoundingClientRect();
    // The sheet rises from the dock itself; fall back to the bottom edge.
    const dock = visibleRect('.tlui-main-toolbar__tools');
    const x = dock ? dock.left + dock.width / 2 : innerWidth / 2;
    const top = dock ? dock.top : innerHeight - 60;
    const theme = editor.getColorMode();
    const instance = editor.getInstanceState();
    const fillProp = styleProp('draw', 'fill');
    const fill = tool === 'draw' && fillProp ? editor.getStyleForNextShape(fillProp) : null;
    const edits = EDITS.map(a => a.shown() ? a.enabled() ? 2 : 1 : 0).join('');
    const signature = [open, active, tool, JSON.stringify(state), theme, color(), instance.opacityForNextShape, fill, edits,
      innerWidth, innerHeight, Math.round(x), Math.round(top), cue && [Math.round(cue.left), Math.round(cue.top), Math.round(cue.width)]].join('|');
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
    // A small chevron inside the selected tool says "tap again"; it takes no input.
    const cueNode = shadow.querySelector('.cue');
    cueNode.hidden = !cue;
    if (cue) {
      cueNode.style.left = Math.round(cue.left + cue.width / 2 - 4) + 'px';
      cueNode.style.top = Math.round(cue.top + 3) + 'px';
      cueNode.style.color = getComputedStyle(button).color;
      cueNode.classList.toggle('open', open);
    }
    const sheet = shadow.querySelector('.sheet');
    sheet.hidden = !open;
    if (!open) return;
    const half = sheet.offsetWidth / 2;
    sheet.style.left = Math.max(8, Math.min(x - half, innerWidth - 2 * half - 8)) + 'px';
    sheet.style.bottom = (innerHeight - top + 8) + 'px';
    sheet.style.maxHeight = Math.max(120, top - 16) + 'px';
    for (const node of shadow.querySelectorAll('[data-edit]')) {
      const action = EDITS.find(a => a.id === node.dataset.edit);
      const flag = edits[EDITS.indexOf(action)];
      node.hidden = flag === '0'; node.disabled = flag === '1';
    }
    const width = state[active].width;
    const input = shadow.querySelector('input');
    input.value = String(toSlider(width));
    input.setAttribute('aria-valuetext', width + ' canvas pixels');
    input.setAttribute('aria-label', preset().name + ' width');
    shadow.querySelector('output').textContent = formatWidth(width);
    const pens = shadow.querySelector('.pens');
    check(pens, node => node.dataset.pen === active);
    for (const node of pens.children) {
      const p = PRESETS.find(item => item.id === node.dataset.pen);
      node.style.setProperty('--swatch', sampleFor(p));
      node.setAttribute('aria-label', p.name + ', ' + formatWidth(state[p.id].width));
    }
    const colors = shadow.querySelector('.colors'), current = color();
    check(colors, node => node.dataset.value === current);
    for (const node of colors.children) node.style.setProperty('--c', swatch(tool, node.dataset.value));
    const opacity = shadow.querySelector('.opacity');
    opacity.hidden = !opacity.querySelector('.chip');
    const near = OPACITY.reduce((a, b) => Math.abs(b - instance.opacityForNextShape) < Math.abs(a - instance.opacityForNextShape) ? b : a);
    check(opacity, node => Number(node.dataset.value) === near);
    const fillRow = shadow.querySelector('.fill');
    fillRow.hidden = fill === null || !fillRow.querySelector('.chip');
    check(fillRow, node => node.dataset.value === fill);
  }
  function detach() {
    if (disposeHandler) disposeHandler(); disposeHandler = null;
    window.removeEventListener('pointerdown', onPointerDown, true);
    window.removeEventListener('pointerup', onPointerUp, true);
    window.removeEventListener('pointercancel', onPointerUp, true);
    window.removeEventListener('click', onClick, true);
    window.removeEventListener('keydown', onKeyDown, true);
    window.removeEventListener('resize', onResize);
    restoreSuppressed(); swatches.clear(); if (root) root.remove(); root = null; shadow = null; editor = null; lastTool = null; lastColor = null; rendered = '';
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
