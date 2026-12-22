import { t } from './i18n.js';
import { formatDate } from './dates.js';
import './inventory-grid.js';
import './smart-entry.js';
import { InventoryWorkbench, element, prefs } from './inventory-submit.js';

const now = () => new Date().toISOString().replace(/\.\d+Z$/, 'Z');
// The column a checked problem marks when its field does not say.
const codeColumns = { 'negative-balance': 'quantity', 'fbo-warehouse-taken': 'warehouse' };

// Board chapters 18–25: every operation kind as shared drafts, a group of rows per operation. Each cell commit
// saves one field on the server, which keeps the rest of the saved entry; Preview and Submit work as on the stock page.
class OperationsWorkbench extends InventoryWorkbench {
  get saveEvent() { return 'operations-save'; }
  get prefix() { return 'operations'; }
  get modeKey() { return 'operations-mode'; }
  connectedCallback() { queueMicrotask(() => this.connect()); }
  connect() {
    if (!this.isConnected || this._connected) return;
    this._connected = true;
    this.workspaceId = this.dataset.workspaceId;
    this.source = this.dataset.source || '';
    this.choices = new Map();
    this.marks = new Map();
    this.windowRequests = new Map();
    this.checks = 0;
    this.scope = {};
    this.grid = this.querySelector('.stock-grid');
    this.notice = this.querySelector('.stock-notice');
    this.setupTable();
    this.status = this.querySelector('.stock-save-status');
    this.submitButton = this.querySelector('.stock-submit');
    this.pendingButton = this.querySelector('.stock-pending-filter');
    this.queued = new Map();
    this.revisions = new Map();
    this.values = new Map();
    this.amending = new Map();
    this.below = [];
    this.smart = this.querySelector('smart-entry');
    this.showModel(JSON.parse(this.dataset.model));
    if (this.mode !== 'units') this.whenListening(() => this.refreshTable());
    this.showMode();

    this.pendingButton.addEventListener('click', () => { if (this.scope.pending) this.leavePreview(); else this.enterPreview(); });
    this.addEventListener('stock-edit', event => this.open(event.detail.id));
    this.submitButton.addEventListener('click', () => this.review());
    const menu = this.querySelector('.operations-add');
    menu.addEventListener('change', () => { if (menu.value) this.add(menu.value); menu.value = ''; });
    this.addEventListener('operation-cell', event => {
      // + adds a line; the new line's row is selected once the table returns.
      if (event.detail.field === 'add-line') this.addingLine = { group: event.detail.group, rows: new Set(this.window.rows.map(row => row.id)) };
      this.edit(event.detail);
    });
    this.addEventListener('operation-cancel', event => {
      this.open(event.detail.group);
      this.edit({ ...event.detail, field: 'cancel', value: 'true', target: null });
    });
    // Board 14: the opening a second one conflicts with — a pending one is shown, an accepted one opens for editing.
    this.addEventListener('opening-existing', ({ detail }) => {
      if (detail.record) { this.open(detail.record); return; }
      this.focusRow = detail.entry; this.refreshTable();
    });
    this.addEventListener('operation-copy', event => this.copy(event.detail));
    this.addEventListener('item-history', event => this.toggleRevisions(event.detail));
    this.addEventListener('operation-discard', event => {
      if (this.pending || !window.confirm(event.detail.amends ? t('Discard the pending changes to this operation? The accepted operation stays.')
        : [event.detail.counted ? t('The final stock will differ from Ozon by {p0}.', { p0: event.detail.counted }) : '',
            t('Discard this pending operation? This cannot be undone.')].filter(Boolean).join(' '))) return;
      this.discard({ id: event.detail.entry, revision: Math.max(event.detail.revision, this.revisions.get(event.detail.entry) ?? 0) });
    });
    this.addEventListener('inventory-item-options', event => {
      this.itemsRequest = event.detail.requestId;
      this.emit('operations-items', { requestId: event.detail.requestId, text: event.detail.text, kind: event.detail.target?.kind ?? null });
    });
    this.addEventListener('inventory-catalogue-options', event => {
      this.suppliersRequest = event.detail.requestId;
      this.emit('operations-suppliers', { requestId: event.detail.requestId, text: event.detail.text });
    });
    // Each tick is the member's choice for that row; the selection is checked once it settles.
    this.addEventListener('review-selection', event => {
      if (!this.scope.pending) return;
      for (const { rowId } of this.model.pending) this.choices.set(rowId, event.detail.selected.includes(rowId));
      this.selected = this.chosen(this.model);
      this.grid.selectedEntries = this.selected;
      this.showSubmit();
      this.scheduleCheck();
    });
    // Board 17: the pending opening a sale needs joins the selection, and the check runs again.
    this.addEventListener('opening-select', ({ detail }) => {
      for (const entry of this.model.pending) if (entry['entry-id'] === detail.entry) this.choices.set(entry.rowId, true);
      this.selected = this.chosen(this.model);
      this.grid.selectedEntries = this.selected;
      this.showSubmit();
      this.scheduleCheck();
    });
    // Board 45 slice 5: the Imported filter.
    this.sourceMenu = this.querySelector('.operations-source');
    this.sourceMenu?.addEventListener('change', () => {
      this.source = this.sourceMenu.value;
      history.replaceState(null, '', this.source ? `${location.pathname}?source=${encodeURIComponent(this.source)}` : location.pathname);
      this.refreshTable();
    });
    this.setupSmart();
    // The connection page's Show opens Preview; its openings are shown once the table names them.
    this.showOpenings = this.dataset.openings || null;
    if (this.showOpenings) {
      history.replaceState(null, '', location.pathname);
      this.whenListening(() => this.enterPreview());
    }
    for (const property of ['tableResponse', 'windowResponse', 'historyResponse', 'valuesResponse', 'itemsResponse', 'suppliersResponse', 'reviewResponse', 'checkResponse', 'saveResponse', 'changed']) {
      if (Object.prototype.hasOwnProperty.call(this, property)) { const value = this[property]; delete this[property]; this[property] = value; }
    }
  }
  // A new operation opens in Preview and saves at once with the current time and one empty line.
  add(kind) {
    if (!this.scope.pending) { this.scope = { pending: true }; this.showPreview(); }
    this.edit({ entry: crypto.randomUUID(), revision: 0, kind, field: 'create', value: now(), target: null });
  }
  // Chapter 28: a new operation with the source's values and the current time, opened in Preview; right below its
  // source wherever both show.
  copy({ kind, group, source }) {
    const entry = crypto.randomUUID();
    this.below.push({ entry, group });
    this.focusRow = entry;
    if (!this.scope.pending) { this.scope = { pending: true }; this.showPreview(); }
    this.edit({ entry, revision: 0, kind, field: 'copy', value: now(), copies: source, target: null });
  }
  // Edit opens the operation in Preview: an accepted one is there without pending changes yet.
  open(id) {
    this.focusRow = id;
    this.scope = { pending: true, editing: [...new Set([...(this.scope.editing ?? []), id])] };
    this.showPreview();
    this.refreshTable();
  }
  edit(detail) {
    // The first edit of an accepted operation starts a pending revision; more edits before the table returns join it.
    if (!detail.entry && detail.amends && !this.amending.has(detail.amends)) this.amending.set(detail.amends, crypto.randomUUID());
    const id = detail.entry ?? this.amending.get(detail.amends);
    const values = { kind: detail.kind, field: detail.field, value: detail.value ?? '', 'line-id': detail.line ?? '',
      ...(detail.amends ? { amends: detail.amends } : {}), ...(detail.copies ? { copies: detail.copies } : {}),
      ...(detail.side ? { side: detail.side } : {}), ...(detail.referenceName ? { referenceName: detail.referenceName } : {}) };
    const request = { id, values, revision: detail.revision, target: 'target' in detail ? detail.target : detail };
    const slot = `${id}|${detail.line ?? ''}|${detail.field}`;
    if (this.pending) { this.queued.set(slot, request); return; }
    this.save(slot, request);
  }
  showPreview() {
    this.grid.rowDetail = null;
    this.pendingButton.setAttribute('aria-pressed', String(Boolean(this.scope.pending)));
    this.showMode();
  }
  enterPreview() {
    this.scope = { pending: true };
    this.showPreview();
    this.refreshTable();
  }
  leavePreview() {
    this.scope = {};
    this.showPreview();
    this.refreshTable();
  }
  refreshTable() {
    this.tableRequest = crypto.randomUUID();
    this.askedFor = this.lastChange;
    this.emit('operations-query', { requestId: this.tableRequest, preview: Boolean(this.scope.pending),
      mode: this.scope.pending ? 'units' : this.mode, sort: this.order.sort, direction: this.order.direction, filters: this.order.filters,
      editing: this.scope.editing ?? [], below: this.below, source: this.source || null,
      // The server keeps operations already shown in place, and opens the first window at the one to show.
      previous: this.model?.snapshot ?? null, anchor: this.focusRow ?? this.addingLine?.group ?? null,
      // The same view opens where the grid shows rows now.
      start: this.viewKey() === this.queryKey ? this.grid.model?.viewport?.start ?? 0 : 0 });
  }
  // Board 41 · whether to wait for the calculated openings, accept them first or enter them by hand, per store.
  showOpeningMessages() {
    const messages = this.scope.pending ? this.model.openingStock ?? [] : [];
    this.querySelector('.operations-openings').replaceChildren(...messages.map(message => {
      const line = element('p', { className: 'catalogue-notice', textContent: message.text });
      if (message.show) {
        const show = element('button', { type: 'button', textContent: t('Show') });
        show.addEventListener('click', () => this.filterOpenings(message));
        line.append(' ', show);
      }
      return line;
    }));
    const asked = messages.find(message => message['connection-id'] === this.showOpenings);
    if (this.scope.pending && this.model.openingStock) this.showOpenings = null;
    if (asked?.show) this.filterOpenings(asked);
  }
  // Only this store's openings, by the source and type filters a member has too.
  filterOpenings({ source, kind }) {
    this.source = source;
    if (this.sourceMenu) this.sourceMenu.value = source;
    history.replaceState(null, '', `${location.pathname}?source=${encodeURIComponent(source)}`);
    this.setFilters({ kind: [{ type: 'eq', value: kind }] });
  }
  // Rows Preview includes: only the ones the member ticked; Preview opens with nothing ticked (round 2).
  chosen(model) {
    return model.pending.map(entry => entry.rowId).filter(id => this.choices.get(id) === true);
  }
  // Marketplace 7 · the selected entries are reviewed 300 ms after the last change; marks show once the answer comes
  // back, and only the newest answer counts. An unchanged selection (ids and revisions) is not checked again.
  scheduleCheck() {
    clearTimeout(this.checkTimer);
    this.checkTimer = setTimeout(() => this.checkSelection(), 300);
  }
  checkSelection() {
    const ids = new Set(this.scope.pending ? this.selected ?? [] : []);
    const rows = [...new Map(this.model.pending.filter(entry => ids.has(entry.rowId)).map(entry => [entry['entry-id'],
      { 'entry-id': entry['entry-id'], revision: Math.max(entry.revision, this.revisions.get(entry['entry-id']) ?? 0) }])).values()];
    const key = JSON.stringify(rows);
    if (key === this.checkKey) return;
    this.checkKey = key;
    if (!rows.length) { this.checkRequest = null; this.showCheck(new Map()); return; }
    this.checkRequest = this.check(rows, `check-${++this.checks}`, { check: true }, 'operations-check');
  }
  // The marks show with the next model the grid gets; while a cell is being edited the answer waits for the editor
  // to close, so it never redraws the grid under the member's typing.
  showCheck(marks) {
    this.marks = marks;
    clearTimeout(this.heldCheck);
    if (this.grid.querySelector('.inventory-cell-editing')) { this.heldCheck = setTimeout(() => this.showCheck(this.marks), 300); return; }
    this.presentModel(this.grid.model?.viewport?.start ?? 0);
  }
  // The server keeps the whole table and answers each window the grid asks for (`operations-window`).
  // A window the newest one already holds is answered here.
  answerWindow({ requestId, queryId, start, count, anchorId }) {
    const { rows, viewport } = this.window;
    const held = anchorId ? rows.some(row => row.id === anchorId)
      : start >= viewport.start && start < Math.max(viewport.end, 1) && (start + (count ?? viewport.windowSize) <= viewport.end || viewport.end >= viewport.totalRows);
    if (queryId === this.queryId && held) {
      queueMicrotask(() => { this.grid.windowResponse = { requestId, queryId, status: 'ok', model: this.shownWindow(this.window, queryId) }; });
      return;
    }
    // One window read at a time: scrolling asks every frame, and each read borrows a database connection on the server.
    // A request made meanwhile replaces the one waiting; the grid only takes the newest.
    if (this.windowInFlight) { this.windowQueued = { requestId, queryId, start, count, anchorId }; return; }
    this.sendWindow({ requestId, queryId, start, anchorId });
  }
  sendWindow({ requestId, queryId, start, anchorId }) {
    this.windowInFlight = requestId;
    this.windowRequests.set(requestId, queryId);
    this.emit('operations-window', { requestId, snapshot: this.model.snapshot, start, anchorId: anchorId ?? null });
  }
  windowSettled(requestId) {
    if (requestId !== undefined && requestId !== this.windowInFlight) return;
    this.windowInFlight = null;
    const next = this.windowQueued;
    this.windowQueued = null;
    if (next) this.answerWindow(next);
  }
  set windowResponse(response) {
    if (response && this.windowInFlight && response.requestId === this.windowInFlight) queueMicrotask(() => this.windowSettled(response.requestId));
    if (!this.grid || !response || !this.windowRequests?.has(response.requestId) || !this.fresh(response)) return;
    const queryId = this.windowRequests.get(response.requestId);
    this.windowRequests.delete(response.requestId);
    if (!response.window) { this.grid.windowResponse = { requestId: response.requestId, queryId, status: 'expired' }; return; }
    if (response.snapshot === this.model.snapshot) this.window = response.window;
    this.grid.windowResponse = { requestId: response.requestId, queryId, status: 'ok', model: this.shownWindow(response.window, queryId) };
  }
  // The newest window of the current table; the grid asks for the one it needs.
  windowModel() { return this.shownWindow(this.window, this.queryId); }
  // A window for the grid, with the problems and warnings of the last check on the cells they concern, for selected
  // rows only.
  shownWindow(window, queryId) {
    const { merges, viewport } = window, rows = this.withOptions(window.rows);
    const model = { ...this.model, ...this.layoutFields, rows, merges, viewport: { ...viewport, queryId, queryKey: this.queryKey } };
    if (!this.marks?.size || !this.scope.pending) return model;
    const selected = new Set(this.selected ?? []), fields = this.model.findingColumns ?? {};
    const at = key => model.columns.findIndex(column => column.key === key);
    return { ...model, rows: model.rows.map(row => {
      const found = selected.has(row.entry) ? (this.marks.get(row.entry) ?? []).filter(mark => !mark.line || mark.line === row.line) : [];
      if (!found.length) return row;
      const cells = [...row.cells];
      const byColumn = new Map();
      for (const mark of found) {
        const x = at(codeColumns[mark.code] ?? fields[mark.field] ?? (mark.line ? 'product' : 'kind'));
        if (x >= 0 && cells[x]) byColumn.set(x, [...(byColumn.get(x) ?? []), mark]);
      }
      for (const [x, marks] of byColumn) {
        const level = marks.some(mark => mark.level === 'error') ? 'error' : 'warning';
        cells[x] = { ...cells[x], className: [cells[x].className, `stock-finding stock-finding-${level}`].filter(Boolean).join(' '),
          title: [...new Set([...(cells[x].title ?? '').split('\n'), ...marks.map(mark => mark.message)])].filter(Boolean).join('\n') };
        const opening = marks.find(mark => mark.opening)?.opening, label = t('Select it too');
        if (opening) cells[x].actions = [...(cells[x].actions ?? []), { type: 'opening-select', id: row.id, entry: opening, label, icon: label, className: 'operations-existing' }];
      }
      return { ...row, cells };
    }) };
  }
  // Select cells name one of the table's shared option lists (`selectOptions`) instead of carrying it.
  withOptions(rows) {
    const lists = this.model.selectOptions ?? {};
    const listed = ({ choices, prefix }) => (prefix ? (lists[choices] ?? []).map(option => (option.value ? { ...option, value: prefix + option.value } : option)) : lists[choices] ?? []);
    return rows.map(row => (row.cells.some(cell => cell?.editor?.choices)
      ? { ...row, cells: row.cells.map(cell => (cell?.editor?.choices ? { ...cell, editor: { ...cell.editor, options: listed(cell.editor) } } : cell)) }
      : row));
  }
  hiddenSelected() {
    const shown = new Set(this.model.pending.filter(entry => entry.shown).map(entry => entry.rowId));
    return this.selected.filter(id => !shown.has(id)).length;
  }
  // Filter values for the smart input, asked of the server once per field and table.
  columnValues(key) {
    if (this.columnCache?.snapshot !== this.model.snapshot) this.columnCache = { snapshot: this.model.snapshot, byKey: new Map() };
    if (!this.columnCache.byKey.has(key)) {
      this.columnCache.byKey.set(key, []);
      this.emit('operations-values', { requestId: crypto.randomUUID(), snapshot: this.model.snapshot, key });
    }
    return this.columnCache.byKey.get(key);
  }
  set valuesResponse(response) {
    if (!this.grid || !response || !this.fresh(response) || response.snapshot !== this.columnCache?.snapshot) return;
    this.columnCache.byKey.set(response.key, response.values ?? []);
    this.smart.render();
  }
  showModel(model) {
    this.model = model;
    this.window = { rows: model.rows, merges: model.merges, viewport: model.viewport };
    if (!this.scope.pending) { this.choices.clear(); this.marks = new Map(); this.checkKey = null; this.checkRequest = null; clearTimeout(this.checkTimer); clearTimeout(this.heldCheck); }
    this.selected = this.scope.pending ? this.chosen(model) : null;
    if (!this.pending && !this.queued.size) this.amending.clear();
    if (this.grid.rowDetail) this.requestRevisions();
    this.presentModel(model.viewport.start);
    if (this.focusRow && model.focusRowId && (this.scope.pending || this.linkedRow)) { this.grid.selectRow(model.focusRowId); this.focusRow = null; this.linkedRow = false; }
    const added = this.addingLine && model.rows.find(row => row.groupId === this.addingLine.group && !this.addingLine.rows.has(row.id));
    const goods = added?.cells.find(cell => cell.editor?.type === 'goods');
    if (added) this.addingLine = null;
    if (goods) this.grid.whenReady.then(() => this.grid.focusField(goods.target.id, goods.target.path));
    this.smart.context = this.smartContext();
    this.pendingButton.classList.toggle('has-pending', Boolean(model.pending.length) && !this.scope.pending);
    // Round 2: outside Preview the eye button says how many operations wait there.
    const waiting = new Set(model.pending.map(entry => entry['entry-id'])).size;
    if (waiting && !this.scope.pending) this.pendingButton.dataset.count = String(waiting); else delete this.pendingButton.dataset.count;
    this.grid.selectedEntries = this.selected ?? [];
    this.showSubmit();
    if (this.scope.pending) this.scheduleCheck();
    this.showOpeningMessages();
  }
  // Revisions of an accepted operation, below its rows, read from the server when opened and after each refresh.
  toggleRevisions({ id, row, expanded }) {
    if (expanded) { this.grid.rowDetail = null; return; }
    this.revisionsOf = id;
    this.revisionsRow = row;
    this.revisionsNode = element('div', { className: 'stock-history', id: 'history-panel' });
    this.requestRevisions();
  }
  requestRevisions() {
    this.historyRequest = crypto.randomUUID();
    this.emit('operations-history', { requestId: this.historyRequest, snapshot: this.model.snapshot, id: this.revisionsOf, row: this.revisionsRow });
  }
  // Gone from the table, or without revisions, the panel closes.
  set historyResponse(response) {
    if (!this.grid || !response || response.requestId !== this.historyRequest || !this.fresh(response)) return;
    if (!response.revisions) { this.grid.rowDetail = null; return; }
    this.showRevisions(response);
    if (this.grid.rowDetail?.node !== this.revisionsNode) this.grid.rowDetail = { rowId: this.revisionsRow, node: this.revisionsNode };
  }
  showRevisions({ revisions, provenance }) {
    this.revisionsNode.replaceChildren(...this.provenanceNodes(provenance), element('table',{ className: 'stock-history-rows operations-revisions' },
      element('thead', {}, element('tr', {}, ...['Revision', 'Recorded at', 'Member', 'Occurred at', 'Facts', 'Reason'].map(label => element('th', { textContent: t(label) })))),
      element('tbody', {}, ...revisions.map(revision => element('tr', {},
        element('td', { textContent: `${revision.revision}${revision.cancelled ? ` ${t('(cancelled)')}` : ''}` }),
        element('td', { textContent: formatDate(revision.recordedAt) }),
        element('td', { textContent: revision.actor }),
        element('td', { textContent: formatDate(revision.occurredAt) }),
        element('td', {}, ...(revision.facts.length ? revision.facts : ['—']).map(fact => element('div', { textContent: fact }))),
        element('td', { textContent: revision.reason }))))));
  }
  // Board 45 slice 9 · Imported Operation Details: an accepted imported record's provenance, read-only, above its
  // revisions. The server sends it translated and without buyer data.
  provenanceNodes(details) {
    if (!details) return [];
    // The Source column names the connection; rows with nothing to say are left out.
    const later = details.later.map(({ revision, observedAt, status }) => [revision, observedAt && formatDate(observedAt), status].filter(Boolean).join(' · '));
    const rows = [
      ['Source operation', [details.operation]], ['Source revision', [String(details.revision)]],
      ['Accepted by', [`${details.acceptedBy} · ${details.how}`]], ['Accepted at', [formatDate(details.acceptedAt)]],
      ['Mappings', details.lines], ['Later source revisions', later], ['Pending proposal', details.pending ? [details.pending] : []],
    ].filter(([, values]) => values.length);
    return [element('dl', { className: 'operations-provenance' },
      ...rows.flatMap(([label, values]) => [element('dt', { textContent: t(label) }), element('dd', {}, ...values.map(value => element('div', { textContent: value })))]))];
  }
  set itemsResponse(response) {
    if (!this.grid || !response || !this.fresh(response)) return;
    if (response.requestId === this.smartItemsRequest) { this.smart.items = response.options ?? []; return; }
    if (response.requestId === this.itemsRequest) this.grid.itemOptionsResponse = response;
  }
  set saveResponse(response) {
    const request = this.pending;
    const answered = request?.slot === 'smart' && response?.commandId === request.commandId;
    if (answered && response.status === 'ok') { this.smart.finish(); this.scope = { pending: true }; this.focusRow = request.id; this.showPreview(); }
    super.saveResponse = response;
    if (answered) { this.smart.busy = false; if (response.status !== 'ok') this.smart.error = response.message; }
  }

  // Smart input: filters the table, or builds one operation field by field; Done saves it as one shared entry.
  // The unfinished addition lives only in this browser until Done or Cancel (board chapter 18).
  smartContext() {
    const choices = () => this.model.choices;
    const kindOf = draft => choices().kinds.find(kind => kind.kind === draft.kind);
    // An opening may say that nothing was there; every other operation moves units.
    const least = draft => (draft.kind === 'opening' ? 0 : 1);
    const fields = draft => {
      const kind = kindOf(draft), choose = (rows, prefix = '') => rows.map(row => ({ value: prefix + row.id, label: row.name }));
      const select = options => ({ type: 'select', allowEmpty: true, options });
      const { suppliers, stores } = choices(), warehouses = choose(choices().warehouses);
      const head = [];
      if (kind.kind === 'payment') head.push({ key: 'direction', label: t('Direction'), required: true, editor: select([{ value: 'in', label: t('Payment received') }, { value: 'out', label: t('Payment made') }]) });
      if (kind.kind === 'purchase') head.push({ key: 'supplier', label: t('Supplier'), required: true, editor: { type: 'text' }, suggest: suppliers.map(row => ({ value: row.name, label: row.name })) });
      else if (kind.party === 'supplier') head.push({ key: 'supplier', label: t('Supplier'), required: true, editor: select(choose(suppliers)) });
      if (kind.party === 'store') head.push({ key: 'store', label: t('Store'), editor: select(choose(stores)) });
      if (kind.party === 'either') head.push({ key: 'counterparty', label: t('Supplier or store'), required: true, editor: select([...choose(suppliers, 'supplier:'), ...choose(stores, 'store:')]) });
      // Board 21 · each side offers every warehouse but the other side's.
      const other = key => select(warehouses.filter(option => option.value !== draft.values[key]));
      if (kind.kind === 'transfer') head.push({ key: 'from-warehouse', label: t('From warehouse'), required: true, editor: other('to-warehouse') }, { key: 'to-warehouse', label: t('To warehouse'), required: true, editor: other('from-warehouse') });
      if (kind.kind === 'payment') head.push({ key: 'amount', label: t('Amount'), required: true, editor: { type: 'decimal' } });
      const lines = draft.lines.flatMap((line, index) => {
        const same = draft.lines.slice(0, index).filter(other => other.side === line.side).length;
        const name = text => [line.side ? t(line.side === 'input' ? 'Input' : 'Output') : '', text, same ? same + 1 : ''].filter(Boolean).join(' ');
        return [
          { key: `lines/${index}/item`, label: name(t('Stock item')), required: true, editor: { type: 'goods' } },
          { key: `lines/${index}/quantity`, label: name(t('Quantity')), required: true, editor: { type: 'quantity', min: least(draft) } },
          kind.kind !== 'transfer' && { key: `lines/${index}/warehouse`, label: name(t('Warehouse')), editor: select(warehouses) },
          kind.price && { key: `lines/${index}/price`, label: name(t(kind.kind === 'opening' ? 'Unit cost' : 'Unit price')), editor: { type: 'decimal' } },
        ].filter(Boolean);
      });
      return [...head, ...lines, { key: 'occurred-at', label: t('Occurred at'), editor: { type: 'date' } }, { key: 'reason', label: t('Reason'), required: kind.reason, editor: { type: 'text' } }];
    };
    return {
      placeholder: t('Search or add… choose fields or type a value'), addLabel: t('Add operation'), typeHint: t('Choose an operation type'),
      searchKey: 'product', searchHint: t('Stock item begins with'),
      notReady: draft => (draft.kind === 'transfer' && draft.values['from-warehouse'] && draft.values['from-warehouse'] === draft.values['to-warehouse']
        ? t('A transfer needs different source and destination locations.') : t('Check the quantities, amount and warehouses.')),
      kinds: () => choices().kinds, columns: () => this.filterColumns(), columnValues: key => this.columnValues(key), fields,
      // An opening's date is found at save unless the member sets one.
      begin: kind => ({ kind, values: kind === 'opening' ? {} : { 'occurred-at': now() }, lines: kind === 'payment' ? [] : kind === 'production' ? [{ side: 'input' }, { side: 'output' }] : [{}] }),
      lineKinds: draft => (draft.kind === 'production' ? [{ side: 'input', label: t('Add input') }, { side: 'output', label: t('Add output') }]
        : draft.kind === 'payment' ? [] : [{ side: null, label: t('Add line') }]),
      // An item may be new only where the kind creates items.
      allowsNew: (key, draft) => kindOf(draft).newItems === 'all' || (kindOf(draft).newItems === 'outputs' && draft.lines[key.split('/')[1]]?.side === 'output'),
      ready: draft => (draft.kind !== 'payment' || Number(draft.values.amount) > 0)
        && (draft.kind !== 'transfer' || draft.values['from-warehouse'] !== draft.values['to-warehouse'])
        && (draft.kind !== 'production' || ['input', 'output'].every(side => draft.lines.some(line => line.side === side)))
        && draft.lines.every(line => Number(line.quantity) >= least(draft)),
    };
  }
  // By member too: another account in the same browser must not see it.
  get additionKey() { return `addition.${this.dataset.userId}.${this.workspaceId}`; }
  setupSmart() {
    // Additions kept before v0.5.12 do not say whose they are.
    prefs.remove(`addition.${this.workspaceId}`);
    this.smart.addEventListener('smart-draft', event => prefs.set(this.additionKey, JSON.stringify(event.detail)));
    this.smart.addEventListener('smart-filter', event => this.setFilters({ ...this.order.filters, [event.detail.key]: [{ type: 'begins', value: event.detail.value }] }));
    this.smart.addEventListener('smart-items', event => {
      this.smartItemsRequest = crypto.randomUUID();
      this.emit('operations-items', { requestId: this.smartItemsRequest, text: event.detail.text, kind: this.smart.draft?.kind ?? null });
    });
    this.smart.addEventListener('smart-done', event => {
      if (this.pending) { this.smart.busy = false; return; }
      this.pending = { kind: 'save', id: crypto.randomUUID(), slot: 'smart', revision: 0, values: event.detail.values, commandId: crypto.randomUUID(), target: null };
      this.setStatus('Saving');
      this.emit('operations-add', { workspaceId: this.workspaceId, entryId: this.pending.id, ...event.detail, commandId: this.pending.commandId });
    });
    document.addEventListener('keydown', event => {
      if ((event.metaKey || event.ctrlKey) && !event.altKey && !event.isComposing && event.key.toLowerCase() === 'k' && this.isConnected) { event.preventDefault(); this.smart.focusInput(); }
    });
    const asked = location.hash.match(/add=([a-z-]+)/)?.[1];
    if (asked) history.replaceState(null, '', location.pathname);
    // Board 45 slice c · a Stock differences row opens its pending Transfer here.
    const linked = location.hash.match(/entry=([^&]+)/)?.[1];
    if (linked) { this.focusRow = decodeURIComponent(linked); this.linkedRow = true; history.replaceState(null, '', location.pathname + location.search); }
    let kept = null;
    try { kept = JSON.parse(prefs.get(this.additionKey, 'null')); } catch { /* unreadable draft */ }
    if (kept?.lines) this.smart.resume(kept); else if (asked) this.smart.begin(asked);
  }
  set suppliersResponse(response) {
    if (!this.grid || !response || response.requestId !== this.suppliersRequest || !this.fresh(response)) return;
    this.grid.referenceOptionsResponse = response;
  }
  requestFailed(kind) {
    if (kind === 'save') { this.pending = null; this.smart.busy = false; this.setStatus('Failed', t('Could not save. Your edit is retained; retry when connected.')); }
    else if (kind === 'table' || kind === 'window') {
      // A failed read no longer holds back reads for later changes.
      if (kind === 'table') (this.handled ||= new Set()).add(this.tableRequest);
      else { this.windowRequests.delete(this.windowInFlight); this.windowInFlight = null; this.windowQueued = null; }
      this.retryNotice(this.notice, () => this.refreshTable());
    }
    else if (kind === 'check') this.checkFailed();
    else if (kind === 'review') this.setStatus('Failed', t('Could not check the pending changes. Try again.'));
    else if (kind === 'items') { this.smart.items = []; this.grid.itemOptionsResponse = { requestId: this.itemsRequest, status: 'failed', options: [] }; }
    else if (kind === 'suppliers') this.grid.referenceOptionsResponse = { requestId: this.suppliersRequest, status: 'failed', options: [] };
  }
}

customElements.define('operations-workbench', OperationsWorkbench);
