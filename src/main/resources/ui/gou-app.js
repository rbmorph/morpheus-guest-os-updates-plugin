/* Guest OS Updates - browser app (no dependencies).
 * Mounted on every element with class "gou-app". Modes:
 *   dashboard  compliance overview, update groups, run history
 *   instance   the servers behind one instance
 *   server     one server: pending updates, last install, history
 * All text is inserted with textContent; nothing from the API is parsed as HTML.
 */
(function () {
	'use strict';
	var VERSION = '1.0.0';
	if (window.GuestOsUpdates && window.GuestOsUpdates.version === VERSION) {
		window.GuestOsUpdates.mountAll();
		return;
	}

	// ------------------------------------------------------------------ host page (embedded mode)
	// Morpheus pages only run scripts that carry the page's own CSP nonce, and the integration page and tabs load
	// plugin HTML in a separate request with a different nonce. So inside Morpheus the dashboard runs in a
	// same-origin iframe; dialogs, toasts and the theme come from the Morpheus page around it.
	var HOST = (function () {
		try { if (window.parent && window.parent !== window && window.parent.document && window.frameElement) return window.parent; } catch (e) { }
		return window;
	})();
	var HDOC = HOST.document;
	var EMBEDDED = HOST !== window;

	// ------------------------------------------------------------------ DOM helpers
	function el(tag, attrs) {
		var node = document.createElement(tag);
		var children = Array.prototype.slice.call(arguments, 2);
		if (attrs) {
			Object.keys(attrs).forEach(function (k) {
				var v = attrs[k];
				if (v === null || v === undefined || v === false) return;
				if (k === 'class') node.className = v;
				else if (k === 'text') node.textContent = v;
				else if (k === 'style' && typeof v === 'object') Object.assign(node.style, v);
				else if (k.indexOf('on') === 0 && typeof v === 'function') node.addEventListener(k.substring(2), v);
				else if (k === 'value') node.value = v;
				else if (k === 'checked') node.checked = !!v;
				else if (k === 'selected') node.selected = !!v;
				else if (k === 'disabled') node.disabled = !!v;
				else node.setAttribute(k, v === true ? '' : v);
			});
		}
		append(node, children);
		return node;
	}
	function append(node, children) {
		children.forEach(function (c) {
			if (c === null || c === undefined || c === false) return;
			if (Array.isArray(c)) append(node, c);
			else if (c instanceof Node) node.appendChild(c);
			else node.appendChild(document.createTextNode(String(c)));
		});
		return node;
	}
	function clear(node) { while (node.firstChild) node.removeChild(node.firstChild); return node; }

	// ------------------------------------------------------------------ formatting
	function relTime(ms) {
		if (!ms) return 'never';
		var diff = Date.now() - ms, future = diff < 0;
		var s = Math.abs(diff) / 1000;
		var out;
		if (s < 60) out = 'just now';
		else if (s < 3600) out = Math.round(s / 60) + ' min';
		else if (s < 86400) out = Math.round(s / 3600) + ' h';
		else out = Math.round(s / 86400) + ' d';
		if (out === 'just now') return future ? 'in under a minute' : out;
		return future ? 'in ' + out : out + ' ago';
	}
	function dateTime(ms) {
		if (!ms) return '-';
		try { return new Date(ms).toLocaleString(undefined, { dateStyle: 'medium', timeStyle: 'short' }); }
		catch (e) { return new Date(ms).toLocaleString(); }
	}
	function duration(a, b) {
		if (!a || !b) return '-';
		var s = Math.max(0, Math.round((b - a) / 1000));
		if (s < 60) return s + 's';
		if (s < 3600) return Math.floor(s / 60) + 'm ' + (s % 60) + 's';
		return Math.floor(s / 3600) + 'h ' + Math.floor((s % 3600) / 60) + 'm';
	}
	function plural(n, word) { return n + ' ' + word + (n === 1 ? '' : 's'); }

	var COMPLIANCE = {
		compliant: { label: 'Compliant', cls: 'gou-ok' },
		noncompliant: { label: 'Updates pending', cls: 'gou-warn' },
		stale: { label: 'Stale', cls: 'gou-info' },
		error: { label: 'Check failed', cls: 'gou-bad' },
		unknown: { label: 'Not checked', cls: 'gou-neutral' }
	};
	var OUTCOME = {
		success: { label: 'Succeeded', cls: 'gou-ok' },
		partial: { label: 'Partially failed', cls: 'gou-warn' },
		failed: { label: 'Failed', cls: 'gou-bad' },
		skipped: { label: 'Skipped', cls: 'gou-neutral' },
		running: { label: 'Running', cls: 'gou-info' }
	};
	var PHASES = { queued: 'Queued', checking: 'Checking', starting: 'Starting', installing: 'Installing', restarting: 'Restarting', verifying: 'Verifying' };
	var REBOOT = { ifRequired: 'Restart if required', always: 'Always restart', never: 'Never restart' };
	var DAY_KEYS = ['MON', 'TUE', 'WED', 'THU', 'FRI', 'SAT', 'SUN'];
	var DAY_NAMES = { MON: 'Mon', TUE: 'Tue', WED: 'Wed', THU: 'Thu', FRI: 'Fri', SAT: 'Sat', SUN: 'Sun' };
	var WEEK_NAMES = { '1': 'First', '2': 'Second', '3': 'Third', '4': 'Fourth', last: 'Last' };

	function badge(map, key, extra) {
		var m = map[key] || { label: key || '-', cls: 'gou-neutral' };
		return el('span', { class: 'gou-badge ' + m.cls + (extra ? ' ' + extra : ''), text: m.label });
	}
	function activityBadge(a) {
		if (!a) return null;
		return el('span', { class: 'gou-badge gou-badge-plain gou-info' }, el('span', { class: 'gou-spin' }), ' ', PHASES[a.phase] || a.phase || 'Working');
	}

	function describeSchedule(s) {
		if (!s || !s.applyEnabled) return 'No install schedule';
		var days = (s.daysOfWeek || []).map(function (d) { return DAY_NAMES[d] || d; });
		var when;
		if (s.frequency === 'monthly') {
			when = (WEEK_NAMES[s.weekOfMonth] || s.weekOfMonth) + ' ' + days.join('/') + ' of the month';
			if (Number(s.offsetDays) > 0) when += ' + ' + plural(Number(s.offsetDays), 'day');
		} else {
			when = days.length === 7 ? 'Every day' : 'Every ' + days.join(', ');
		}
		return when + ' at ' + (s.time || '02:00') + ' ' + (s.timezone || 'UTC') + ' (' + (s.windowMinutes || 240) + ' min window)';
	}

	// ------------------------------------------------------------------ http
	var csrfCache = null;
	function csrfFrom(doc) {
		var t = doc && doc.querySelector('meta[name="_csrf"]');
		var h = doc && doc.querySelector('meta[name="_csrf_header"]');
		return t ? { token: t.getAttribute('content'), header: h ? h.getAttribute('content') : 'X-CSRF-TOKEN' } : null;
	}
	/** Morpheus' CSRF token: from this page, the Morpheus page around the iframe, or (standalone) a Morpheus page. */
	function csrf() {
		var found = csrfFrom(document) || csrfFrom(HDOC);
		if (found) return Promise.resolve(found);
		if (csrfCache) return Promise.resolve(csrfCache);
		return fetch('/admin/integrations', { credentials: 'same-origin' }).then(function (r) { return r.text(); }).then(function (html) {
			csrfCache = csrfFrom(new DOMParser().parseFromString(html, 'text/html')) || { token: null, header: 'X-CSRF-TOKEN' };
			return csrfCache;
		}, function () { return { token: null, header: 'X-CSRF-TOKEN' }; });
	}
	function request(url, opts) {
		return fetch(url, Object.assign({ credentials: 'same-origin', headers: { Accept: 'application/json' } }, opts || {}))
			.then(function (r) {
				return r.text().then(function (text) {
					var body = null;
					try { body = text ? JSON.parse(text) : {}; } catch (e) { body = null; }
					if (!r.ok || !body || body.success === false) {
						var msg = (body && (body.msg || body.message)) || ('Request failed (' + r.status + ')');
						if (!body && r.status === 403) msg = 'Request was rejected (403). Check your Guest OS Updates role permission.';
						var err = new Error(msg); err.status = r.status; throw err;
					}
					return body;
				});
			});
	}
	function Api(base) { this.base = base; }
	Api.prototype.get = function (path, params) {
		var q = params ? '?' + new URLSearchParams(Object.keys(params).reduce(function (a, k) {
			if (params[k] !== null && params[k] !== undefined && params[k] !== '') a[k] = params[k];
			return a;
		}, {})).toString() : '';
		return request(this.base + path + q);
	};
	Api.prototype.post = function (path, payload) {
		var base = this.base;
		return csrf().then(function (c) {
			var form = new URLSearchParams();
			form.set('payload', JSON.stringify(payload || {}));
			if (c.token) form.set('_csrf', c.token);
			var headers = { Accept: 'application/json', 'Content-Type': 'application/x-www-form-urlencoded; charset=UTF-8', 'X-Requested-With': 'XMLHttpRequest' };
			if (c.token) headers[c.header] = c.token;
			return request(base + path, { method: 'POST', headers: headers, body: form.toString() });
		});
	};

	// ------------------------------------------------------------------ toasts & modals
	function isDarkTheme() {
		try {
			var bg = HOST.getComputedStyle(HDOC.body).backgroundColor;
			var m = bg.match(/\d+/g);
			if (!m || (m.length === 4 && Number(m[3]) === 0)) return false;
			return (0.299 * m[0] + 0.587 * m[1] + 0.114 * m[2]) < 110;
		} catch (e) { return false; }
	}
	function toast(msg, kind) {
		var host = HDOC.querySelector('.gou-toasts');
		if (!host) { host = el('div', { class: 'gou-toasts' }); HDOC.body.appendChild(host); }
		var t = el('div', { class: 'gou-toast' + (kind ? ' gou-toast-' + kind : ''), text: msg });
		host.appendChild(t);
		setTimeout(function () { if (t.parentNode) t.parentNode.removeChild(t); }, kind === 'bad' ? 9000 : 5000);
	}
	function modal(title, body, buttons, opts) {
		opts = opts || {};
		var wrap = el('div', { class: 'gou-modal-wrap' + (isDarkTheme() ? ' gou-dark' : '') });
		var close = function () {
			if (wrap.parentNode) wrap.parentNode.removeChild(wrap);
			HDOC.removeEventListener('keydown', onKey);
			if (HDOC !== document) document.removeEventListener('keydown', onKey);
			if (opts.onClose) opts.onClose();
		};
		var onKey = function (e) { if (e.key === 'Escape') close(); };
		var foot = el('div', { class: 'gou-modal-foot' });
		(buttons || [{ label: 'Close' }]).forEach(function (b) {
			var btn = el('button', { class: 'gou-btn' + (b.primary ? ' gou-btn-primary' : '') + (b.danger ? ' gou-btn-danger' : ''), type: 'button', text: b.label });
			btn.addEventListener('click', function () {
				if (!b.action) { close(); return; }
				btn.disabled = true;
				Promise.resolve(b.action()).then(function (keepOpen) { if (keepOpen !== true) close(); else btn.disabled = false; })
					.catch(function (e) { btn.disabled = false; toast(e.message, 'bad'); });
			});
			foot.appendChild(btn);
		});
		var dialog = el('div', { class: 'gou-modal' + (opts.wide ? ' gou-wide' : ''), role: 'dialog', 'aria-modal': 'true' },
			el('div', { class: 'gou-modal-head' }, el('h3', { text: title }), el('button', { class: 'gou-x', type: 'button', 'aria-label': 'Close', onclick: close }, '×')),
			el('div', { class: 'gou-modal-body' }, body),
			foot);
		wrap.appendChild(dialog);
		wrap.addEventListener('mousedown', function (e) { if (e.target === wrap) close(); });
		// Keyboard focus may still be inside the iframe when the dialog opens on the host page: listen in both.
		HDOC.addEventListener('keydown', onKey);
		if (HDOC !== document) document.addEventListener('keydown', onKey);
		HDOC.body.appendChild(wrap);
		return { close: close, body: dialog.querySelector('.gou-modal-body') };
	}

	function kv(rows) {
		var dl = el('dl', { class: 'gou-dl' });
		rows.forEach(function (r) { if (r) { dl.appendChild(el('dt', { text: r[0] })); dl.appendChild(append(el('dd'), [r[1] === null || r[1] === undefined || r[1] === '' ? '-' : r[1]])); } });
		return dl;
	}
	function formRow(label, input, help) {
		return el('div', { class: 'gou-form-row' }, el('label', { text: label }), input, help ? el('div', { class: 'gou-help', text: help }) : null);
	}
	function checkbox(label, checked) {
		var input = el('input', { type: 'checkbox', checked: checked });
		return { input: input, node: el('label', { class: 'gou-check-label' }, input, label) };
	}
	function select(options, value) {
		var s = el('select', { class: 'gou-select' });
		options.forEach(function (o) { s.appendChild(el('option', { value: o[0], text: o[1], selected: String(o[0]) === String(value) })); });
		return s;
	}

	// ================================================================== the app
	function App(root) {
		this.root = root;
		this.mode = root.getAttribute('data-mode') || 'dashboard';
		this.api = new Api(root.getAttribute('data-base') || '/plugin/guest-os-updates');
		this.canWrite = root.getAttribute('data-can-write') === 'true';
		this.serverId = root.getAttribute('data-server-id') || '';
		this.serverIds = root.getAttribute('data-server-ids') || '';
		this.instanceId = root.getAttribute('data-instance-id') || '';
		this.title = root.getAttribute('data-title') || 'Guest OS Updates';
		this.state = { tab: 'servers', q: '', os: '', group: '', status: '', sort: 'name', dir: 1, selected: {}, history: null, trendDays: 90, trend: null, trendGroup: '', showTables: {} };
		this.data = null;
		this.timer = null;
	}

	App.prototype.start = function () {
		var self = this;
		if (this.mode === 'server') return this.loadServer();
		return this.load().catch(function (e) { self.fail(e); });
	};

	App.prototype.fail = function (e) {
		clear(this.root).appendChild(el('div', { class: 'gou-alert gou-alert-bad' }, el('strong', { text: 'Guest OS Updates could not load' }), e.message));
	};

	App.prototype.alive = function () { return document.body.contains(this.root); };

	App.prototype.schedule = function (busy) {
		var self = this;
		clearTimeout(this.timer);
		this.timer = setTimeout(function () {
			if (!self.alive()) return;
			if (HDOC.querySelector('.gou-modal-wrap')) { self.schedule(busy); return; }
			(self.mode === 'server' ? self.loadServer(true) : self.load(true)).catch(function () { self.schedule(busy); });
		}, busy ? 12000 : 60000);
	};

	App.prototype.load = function (quiet, refresh) {
		var self = this;
		var params = {};
		if (refresh) params.refresh = '1';
		if (this.mode === 'instance') {
			if (this.instanceId) params.instanceId = this.instanceId;
			else params.serverIds = this.serverIds || '0';
		}
		return this.api.get('/api/summary', params).then(function (data) {
			self.data = data;
			self.canWrite = !!data.canWrite;
			if (self.state.tab === 'history' && self.mode === 'dashboard') return self.loadHistory().then(function () { self.render(); });
			self.render();
		}).then(function () {
			var d = self.data;
			self.schedule((d.stats && d.stats.busy > 0) || (d.activeRuns && d.activeRuns.length > 0));
		}, function (e) { if (!quiet) throw e; self.schedule(false); });
	};

	App.prototype.loadHistory = function () {
		var self = this;
		return this.api.get('/api/history', { max: 100 }).then(function (h) { self.state.history = h.history || []; });
	};

	// ------------------------------------------------------------------ dashboard / instance rendering
	App.prototype.render = function () {
		hideTip();
		var root = clear(this.root);
		var d = this.data;
		root.appendChild(this.renderHeader());
		root.appendChild(this.renderKpis(d.stats));
		if (d.activeRuns && d.activeRuns.length) root.appendChild(this.renderActiveRuns(d.activeRuns));
		if (this.mode === 'dashboard') {
			var self = this;
			var tabs = [['servers', 'Servers', d.servers.length], ['insights', 'Insights', null], ['groups', 'Update Groups', d.groups.length], ['history', 'History', null]];
			root.appendChild(el('div', { class: 'gou-tabs', role: 'tablist' }, tabs.map(function (t) {
				return el('button', { class: 'gou-tab' + (self.state.tab === t[0] ? ' gou-active' : ''), type: 'button', role: 'tab',
					onclick: function () { self.switchTab(t[0]); } }, t[1], t[2] !== null ? el('span', { class: 'gou-count', text: t[2] }) : null);
			})));
			if (this.state.tab === 'groups') root.appendChild(this.renderGroups());
			else if (this.state.tab === 'insights') root.appendChild(this.renderInsights());
			else if (this.state.tab === 'history') root.appendChild(this.renderHistory());
			else root.appendChild(this.renderServers());
		} else {
			root.appendChild(this.renderServers());
		}
	};

	App.prototype.switchTab = function (tab) {
		var self = this;
		this.state.tab = tab;
		if (tab === 'history') {
			this.loadHistory().then(function () { self.render(); }, function (e) { toast(e.message, 'bad'); });
		}
		this.render();
	};

	App.prototype.renderHeader = function () {
		var self = this, d = this.data, s = d.settings || {};
		var sub = this.mode === 'instance'
			? 'Operating system updates for the servers in this instance'
			: 'Checks every ' + (s.scanIntervalHours ? plural(s.scanIntervalHours, 'hour') : '(automatic checks off)') +
			  ' · compliance counts ' + (s.complianceSecurityOnly ? 'security updates only' : 'all pending updates');
		var actions = el('div', { class: 'gou-actions' },
			el('button', { class: 'gou-btn', type: 'button', onclick: function () { self.load(false, true).catch(function (e) { toast(e.message, 'bad'); }); } }, '↻ Refresh'));
		if (this.mode === 'dashboard' && this.canWrite) {
			actions.appendChild(el('button', { class: 'gou-btn gou-btn-primary', type: 'button', onclick: function () { self.editGroup(null); } }, '+ Update Group'));
		}
		return el('div', { class: 'gou-header' },
			el('div', null, el('h2', { class: 'gou-title', text: this.mode === 'instance' ? 'OS Updates' : 'Guest OS Updates' }), el('div', { class: 'gou-subtitle', text: sub })),
			actions);
	};

	App.prototype.renderKpis = function (st) {
		var self = this;
		var total = st.total || 0;
		function tile(key, label, value, note, cls) {
			return el('div', { class: 'gou-kpi ' + cls + (self.state.status === key ? ' gou-active' : ''), title: 'Filter servers',
				onclick: function () { self.state.status = self.state.status === key ? '' : key; self.state.tab = 'servers'; self.render(); } },
				el('div', { class: 'gou-kpi-label', text: label }), el('div', { class: 'gou-kpi-value', text: value }), note ? el('div', { class: 'gou-kpi-note', text: note }) : null);
		}
		var meter = el('div', { class: 'gou-meter' });
		var cc = chartColors();
		STATE_ORDER.forEach(function (k) { if (total && st[k]) meter.appendChild(el('span', { style: { width: (100 * st[k] / total) + '%', background: cc[k] }, title: STATE_LABEL[k] + ': ' + st[k] })); });
		var compliance = el('div', { class: 'gou-kpi gou-ok' + (self.state.status === 'compliant' ? ' gou-active' : ''),
			onclick: function () { self.state.status = self.state.status === 'compliant' ? '' : 'compliant'; self.state.tab = 'servers'; self.render(); } },
			el('div', { class: 'gou-kpi-label', text: 'Compliance' }),
			el('div', { class: 'gou-kpi-value', text: st.compliancePercent === null || st.compliancePercent === undefined ? '-' : st.compliancePercent + '%' }),
			el('div', { class: 'gou-kpi-note', text: st.compliant + ' of ' + plural(total, 'server') + ' compliant' }), meter);
		return el('div', { class: 'gou-kpis' },
			compliance,
			tile('noncompliant', 'Updates pending', st.noncompliant, plural(st.pendingUpdates || 0, 'update') + ' total', 'gou-warn'),
			tile('security', 'Security updates', st.securityServers, plural(st.securityUpdates || 0, 'update') + ' outstanding', 'gou-bad'),
			tile('reboot', 'Restart required', st.rebootRequired, null, 'gou-info'),
			tile('failed', 'Last install failed', st.lastApplyFailed, null, 'gou-bad'),
			tile('attention', 'Not checked / errors', (st.unknown || 0) + (st.error || 0) + (st.stale || 0),
				(st.error || 0) + ' failed · ' + (st.stale || 0) + ' stale', 'gou-neutral'));
	};

	App.prototype.renderActiveRuns = function (runs) {
		var self = this;
		return el('div', { class: 'gou-alert gou-alert-info' },
			el('strong', { text: plural(runs.length, 'update run') + ' in progress' }),
			runs.map(function (r) {
				return el('div', null, el('span', { class: 'gou-spin' }), ' ', r.title + ': ' + r.doneCount + ' of ' + r.serverCount + ' done',
					r.failedCount ? ' (' + r.failedCount + ' failed)' : '', ' · ', el('button', { class: 'gou-link', type: 'button', text: 'details', onclick: function () { self.showRun(r.id); } }));
			}));
	};

	// ------------------------------------------------------------------ servers table
	App.prototype.filteredServers = function () {
		var st = this.state, q = st.q.trim().toLowerCase();
		var rows = (this.data.servers || []).filter(function (s) {
			if (q && [s.name, s.ip, s.osName, s.groupName, s.cloud].concat(s.labels || []).join(' ').toLowerCase().indexOf(q) < 0) return false;
			if (st.os && s.osType !== st.os) return false;
			if (st.group === '_none' && s.groupId) return false;
			if (st.group && st.group !== '_none' && s.groupId !== st.group) return false;
			switch (st.status) {
				case '': return true;
				case 'security': return s.securityCount > 0;
				case 'reboot': return s.rebootRequired;
				case 'failed': return s.lastApply && (s.lastApply.outcome === 'failed' || s.lastApply.outcome === 'partial');
				case 'attention': return ['unknown', 'error', 'stale'].indexOf(s.compliance) >= 0;
				default: return s.compliance === st.status;
			}
		});
		var key = st.sort, dir = st.dir;
		var rank = { error: 0, noncompliant: 1, stale: 2, unknown: 3, compliant: 4 };
		rows.sort(function (a, b) {
			var x, y;
			if (key === 'compliance') { x = rank[a.compliance]; y = rank[b.compliance]; }
			else if (key === 'pending') { x = a.securityCount * 10000 + a.pendingCount; y = b.securityCount * 10000 + b.pendingCount; }
			else if (key === 'lastScan') { x = a.lastScanAt || 0; y = b.lastScanAt || 0; }
			else { x = String(a[key] || '').toLowerCase(); y = String(b[key] || '').toLowerCase(); }
			return (x < y ? -1 : x > y ? 1 : 0) * dir;
		});
		return rows;
	};

	App.prototype.selectedIds = function () {
		var sel = this.state.selected;
		return Object.keys(sel).filter(function (k) { return sel[k]; }).map(Number);
	};

	App.prototype.renderServers = function () {
		var self = this, st = this.state;
		var rows = this.filteredServers();
		var wrap = el('div');
		var groups = this.data.groups || [];

		var search = el('input', { class: 'gou-input gou-search', type: 'search', placeholder: 'Search servers, IPs, OS…', value: st.q });
		search.addEventListener('input', function () { st.q = search.value; self.refreshTable(); });
		var os = select([['', 'All operating systems'], ['linux', 'Linux'], ['windows', 'Windows']], st.os);
		os.addEventListener('change', function () { st.os = os.value; self.refreshTable(); });
		var statusSel = select([['', 'Any status'], ['compliant', 'Compliant'], ['noncompliant', 'Updates pending'], ['security', 'Security updates pending'],
			['reboot', 'Restart required'], ['failed', 'Last install failed'], ['error', 'Check failed'], ['stale', 'Stale'], ['unknown', 'Not checked']], st.status);
		statusSel.addEventListener('change', function () { st.status = statusSel.value; self.render(); });
		var toolbar = el('div', { class: 'gou-toolbar' }, search, os, statusSel);
		if (this.mode === 'dashboard') {
			var grp = select([['', 'All groups'], ['_none', 'Not in a group']].concat(groups.map(function (g) { return [g.id, g.name]; })), st.group);
			grp.addEventListener('change', function () { st.group = grp.value; self.refreshTable(); });
			toolbar.appendChild(grp);
		}
		toolbar.appendChild(el('span', { class: 'gou-spacer' }));
		this.selectionLabel = el('span', { class: 'gou-selection' });
		toolbar.appendChild(this.selectionLabel);
		if (this.canWrite) {
			this.btnScan = el('button', { class: 'gou-btn', type: 'button', onclick: function () { self.scan(self.selectedIds()); } }, 'Check now');
			this.btnApply = el('button', { class: 'gou-btn gou-btn-primary', type: 'button', onclick: function () { self.applyDialog(self.selectedIds()); } }, 'Install updates…');
			toolbar.appendChild(this.btnScan);
			toolbar.appendChild(this.btnApply);
		}
		toolbar.appendChild(el('button', { class: 'gou-btn', type: 'button', title: 'Download the filtered list as CSV', onclick: function () { self.exportCsv(); } }, 'Export CSV'));
		wrap.appendChild(toolbar);

		this.tableHost = el('div', { class: 'gou-table-wrap' });
		wrap.appendChild(this.tableHost);
		this.fillTable(rows);
		return wrap;
	};

	App.prototype.refreshTable = function () { if (this.tableHost) this.fillTable(this.filteredServers()); };

	App.prototype.updateSelectionUi = function () {
		var n = this.selectedIds().length;
		if (this.selectionLabel) this.selectionLabel.textContent = n ? n + ' selected' : '';
		if (this.btnScan) this.btnScan.disabled = n === 0;
		if (this.btnApply) this.btnApply.disabled = n === 0;
	};

	App.prototype.fillTable = function (rows) {
		var self = this, st = this.state;
		var host = clear(this.tableHost);
		var visibleIds = {};
		rows.forEach(function (r) { visibleIds[r.id] = true; });
		Object.keys(st.selected).forEach(function (k) { if (!visibleIds[k]) delete st.selected[k]; });

		if (!rows.length) {
			host.appendChild(el('div', { class: 'gou-empty', text: (this.data.servers || []).length ? 'No servers match the current filters.' :
				'No managed Linux or Windows servers found. Servers must be managed by Morpheus (agent installed or converted to managed).' }));
			this.updateSelectionUi();
			return;
		}
		function th(label, key, cls) {
			var arrow = st.sort === key ? (st.dir > 0 ? ' ▲' : ' ▼') : '';
			return el('th', { class: (key ? 'gou-sortable ' : '') + (cls || ''), onclick: key ? function () {
				if (st.sort === key) st.dir = -st.dir; else { st.sort = key; st.dir = 1; }
				self.refreshTable();
			} : null }, label + arrow);
		}
		var all = el('input', { type: 'checkbox', 'aria-label': 'Select all', checked: rows.every(function (r) { return st.selected[r.id]; }) });
		all.addEventListener('change', function () { rows.forEach(function (r) { st.selected[r.id] = all.checked; }); self.refreshTable(); });
		var head = el('tr', null,
			this.canWrite ? el('th', { class: 'gou-check' }, all) : null,
			th('Server', 'name'), th('OS', 'osName'), this.mode === 'dashboard' ? th('Group', 'groupName') : null,
			th('Status', 'compliance'), th('Pending', 'pending', 'gou-num'), th('Last check', 'lastScan'), th('Last install', null), th('Via', 'method'));
		var body = el('tbody');
		rows.forEach(function (r) {
			var cb = el('input', { type: 'checkbox', 'aria-label': 'Select ' + r.name, checked: !!st.selected[r.id] });
			cb.addEventListener('click', function (e) { e.stopPropagation(); });
			cb.addEventListener('change', function () { st.selected[r.id] = cb.checked; tr.classList.toggle('gou-selected', cb.checked); self.updateSelectionUi(); });
			var statusCell = el('td', null, r.activity ? activityBadge(r.activity) : badge(COMPLIANCE, r.compliance),
				r.rebootRequired ? el('div', { class: 'gou-sub', text: '⟳ restart required' }) : null,
				(r.connectionError || r.scanError) && !r.activity ? el('div', { class: 'gou-sub gou-sec', title: r.connectionError || r.scanError, text: 'Last check failed' }) : null);
			var pending = el('td', { class: 'gou-num' }, r.lastScanAt ? String(r.pendingCount) : '-',
				r.securityCount ? el('div', { class: 'gou-sub gou-sec', text: r.securityCount + ' security' }) : null);
			var la = r.lastApply;
			var lastInstall = el('td', null, la ? [badge(OUTCOME, la.outcome), el('div', { class: 'gou-sub', text: relTime(la.finishedAt) + (la.installedCount ? ' · ' + plural(la.installedCount, 'update') : '') })] : el('span', { class: 'gou-sub', text: '-' }));
			var tr = el('tr', { class: 'gou-clickable' + (st.selected[r.id] ? ' gou-selected' : ''), onclick: function () { self.showServer(r.id); } },
				self.canWrite ? el('td', { class: 'gou-check' }, cb) : null,
				el('td', null, el('div', { class: 'gou-name', text: r.name }), el('div', { class: 'gou-sub', text: [r.ip, r.cloud].filter(Boolean).join(' · ') })),
				el('td', null, el('div', { text: r.osName || (r.osType === 'windows' ? 'Windows' : 'Linux') }), el('div', { class: 'gou-sub', text: r.packageManager || '' })),
				self.mode === 'dashboard' ? el('td', null, r.groupName ? el('span', { class: 'gou-chip', text: r.groupName }) : el('span', { class: 'gou-sub', text: '-' })) : null,
				statusCell, pending,
				el('td', { title: dateTime(r.lastScanAt) }, relTime(r.lastScanAt)),
				lastInstall,
				el('td', null, el('span', { class: 'gou-sub', text: r.method || (r.agent ? 'agent' : (r.osType === 'windows' ? 'winrm' : 'ssh')) })));
			body.appendChild(tr);
		});
		host.appendChild(el('table', { class: 'gou-table' }, el('thead', null, head), body));
		this.updateSelectionUi();
	};

	App.prototype.exportCsv = function () {
		var rows = this.filteredServers();
		var cols = [['Server', 'name'], ['IP', 'ip'], ['OS', 'osName'], ['OS type', 'osType'], ['Group', 'groupName'], ['Compliance', 'compliance'],
			['Pending updates', 'pendingCount'], ['Security updates', 'securityCount'], ['Restart required', 'rebootRequired'],
			['Last check', function (r) { return r.lastScanAt ? new Date(r.lastScanAt).toISOString() : ''; }],
			['Last install', function (r) { return r.lastApply ? r.lastApply.outcome : ''; }],
			['Last install at', function (r) { return r.lastApply && r.lastApply.finishedAt ? new Date(r.lastApply.finishedAt).toISOString() : ''; }],
			['Connection', 'method'], ['Error', function (r) { return r.connectionError || r.scanError || (r.lastApply && r.lastApply.error) || ''; }]];
		var esc = function (v) { v = v === null || v === undefined ? '' : String(v); return /[",\n]/.test(v) ? '"' + v.replace(/"/g, '""') + '"' : v; };
		var lines = [cols.map(function (c) { return esc(c[0]); }).join(',')].concat(rows.map(function (r) {
			return cols.map(function (c) { return esc(typeof c[1] === 'function' ? c[1](r) : r[c[1]]); }).join(',');
		}));
		var blob = new Blob([lines.join('\r\n')], { type: 'text/csv;charset=utf-8' });
		var a = el('a', { href: URL.createObjectURL(blob), download: 'guest-os-updates-' + new Date().toISOString().slice(0, 10) + '.csv' });
		document.body.appendChild(a); a.click(); setTimeout(function () { URL.revokeObjectURL(a.href); a.remove(); }, 1000);
	};

	// ------------------------------------------------------------------ actions
	App.prototype.reload = function () {
		var self = this;
		setTimeout(function () { (self.mode === 'server' ? self.loadServer(true) : self.load(true)).catch(function () { }); }, 1200);
	};

	App.prototype.scan = function (ids) {
		var self = this;
		if (!ids.length) return;
		return this.api.post('/api/scan', { serverIds: ids }).then(function (r) {
			toast(r.msg + (r.busy && r.busy.length ? ' (' + r.busy.length + ' already busy)' : ''), 'ok');
			self.reload();
		}, function (e) { toast(e.message, 'bad'); });
	};

	App.prototype.applyDialog = function (ids, preset) {
		var self = this;
		preset = preset || {};
		if (!ids.length) return;
		var servers = (this.data && this.data.servers || []).filter(function (s) { return ids.indexOf(s.id) >= 0; });
		var pending = servers.reduce(function (a, s) { return a + (s.pendingCount || 0); }, 0);
		var security = servers.reduce(function (a, s) { return a + (s.securityCount || 0); }, 0);
		var secOnly = checkbox('Security updates only', !!preset.securityOnly);
		var reboot = select([['ifRequired', REBOOT.ifRequired], ['always', REBOOT.always], ['never', REBOOT.never]], preset.reboot || 'ifRequired');
		var excludes = el('input', { class: 'gou-input', type: 'text', placeholder: 'e.g. kernel*, docker-ce, KB5034441', value: preset.excludes || '' });
		var batch = el('input', { class: 'gou-input', type: 'number', min: '1', placeholder: 'All at once' });
		var halt = checkbox('Stop if a batch has a failure', false);
		var body = el('div', { class: 'gou-form' },
			el('div', { class: 'gou-preview' }, preset.packages && preset.packages.length
				? 'Install ' + plural(preset.packages.length, 'selected update') + ' on ' + (servers[0] ? servers[0].name : 'this server') + '.'
				: 'Install updates on ' + plural(ids.length, 'server') + (servers.length ? ' (' + plural(pending, 'pending update') + ', ' + security + ' security).' : '.')),
			preset.packages && preset.packages.length ? null : formRow('Scope', secOnly.node, 'Linux: packages from security repositories / advisories. Windows: Security and Critical updates.'),
			el('div', { class: 'gou-form-cols' },
				formRow('Restart', reboot, 'Servers are verified after they come back.'),
				preset.packages && preset.packages.length ? null : formRow('Exclude', excludes, 'Comma separated package names/globs (Linux) or KB numbers / title words (Windows).')),
			ids.length > 1 ? el('div', { class: 'gou-form-cols' },
				formRow('Batch size', batch, 'Servers updated at the same time (rolling).'),
				formRow('On failure', halt.node)) : null);
		modal('Install updates', body, [
			{ label: 'Cancel' },
			{ label: 'Install', primary: true, action: function () {
				return self.api.post('/api/apply', {
					serverIds: ids, securityOnly: secOnly.input.checked, reboot: reboot.value, excludes: excludes.value,
					packages: preset.packages || [], batchSize: batch.value || null, haltOnFailure: halt.input.checked
				}).then(function (r) { toast(r.msg, 'ok'); self.state.selected = {}; self.reload(); });
			} }
		]);
	};

	// ------------------------------------------------------------------ server detail
	App.prototype.showServer = function (id) {
		var self = this;
		var m = modal('Server updates', el('div', { class: 'gou-loading', text: 'Loading…' }), [{ label: 'Close' }], { wide: true });
		this.api.get('/api/server', { serverId: id }).then(function (d) {
			var dialogTitle = m.body.parentNode.querySelector('h3');
			if (dialogTitle) dialogTitle.textContent = d.server.name;
			clear(m.body).appendChild(self.serverView(d, function () { m.close(); }));
		}, function (e) { clear(m.body).appendChild(el('div', { class: 'gou-alert gou-alert-bad', text: e.message })); });
	};

	App.prototype.loadServer = function (quiet) {
		var self = this;
		return this.api.get('/api/server', { serverId: this.serverId }).then(function (d) {
			self.canWrite = !!d.canWrite;
			var root = clear(self.root);
			root.appendChild(self.serverView(d));
			self.schedule(!!d.server.activity);
		}, function (e) { if (!quiet) self.fail(e); else self.schedule(false); });
	};

	App.prototype.serverView = function (d, onAction) {
		var self = this, s = d.server;
		var wrap = el('div');
		var after = function () { if (onAction) onAction(); self.reload(); };

		var actions = el('div', { class: 'gou-actions' });
		if (this.canWrite) {
			actions.appendChild(el('button', { class: 'gou-btn', type: 'button', disabled: !!s.activity, onclick: function () { self.scan([s.id]).then(after); } }, 'Check now'));
			actions.appendChild(el('button', { class: 'gou-btn gou-btn-primary', type: 'button', disabled: !!s.activity || !s.pendingCount,
				onclick: function () { self.data = self.data || { servers: [s] }; if (!self.data.servers.some(function (x) { return x.id === s.id; })) self.data.servers.push(s); self.applyDialog([s.id]); } },
				s.pendingCount ? 'Install ' + plural(s.pendingCount, 'update') + '…' : 'Up to date'));
		}
		wrap.appendChild(el('div', { class: 'gou-header' },
			el('div', null,
				el('div', { class: 'gou-actions' }, s.activity ? activityBadge(s.activity) : badge(COMPLIANCE, s.compliance),
					s.rebootRequired ? el('span', { class: 'gou-badge gou-info', text: 'Restart required' }) : null,
					s.groupName ? el('span', { class: 'gou-chip', text: 'Group: ' + s.groupName + (s.groupVia === 'label' ? ' (by label)' : '') }) : null,
					(s.labels || []).map(function (l) { return el('span', { class: 'gou-chip gou-chip-label', text: l }); })),
				el('div', { class: 'gou-subtitle', text: 'Last checked ' + relTime(s.lastScanAt) + (s.method ? ' via ' + s.method : '') })),
			actions));

		if (s.connectionError) {
			wrap.appendChild(el('div', { class: 'gou-alert gou-alert-bad' }, el('strong', { text: 'Could not reach the server' }), s.connectionError,
				el('div', { class: 'gou-help', text: 'Tried the Morpheus agent first (when installed), then ' + (s.osType === 'windows' ? 'WinRM' : 'SSH') + '. Check the agent status and the server’s stored credentials.' })));
		} else if (s.scanError) {
			wrap.appendChild(el('div', { class: 'gou-alert gou-alert-bad' }, el('strong', { text: 'The update check failed' }), s.scanError));
		}
		(d.warnings || []).forEach(function (w) { wrap.appendChild(el('div', { class: 'gou-alert gou-alert-warn', text: w })); });

		wrap.appendChild(el('div', { class: 'gou-grid' },
			el('div', { class: 'gou-card' }, el('h4', { text: 'System' }), kv([
				['OS', s.osName], ['Kernel / build', d.kernel], ['Package source', d.packageManager], ['Address', s.ip],
				['Agent', s.agent ? 'Installed' : 'Not installed'], ['Last boot', d.lastBoot ? dateTime(Date.parse(d.lastBoot)) : null]])),
			el('div', { class: 'gou-card' }, el('h4', { text: 'Updates' }), kv([
				['Pending', String(s.pendingCount || 0)], ['Security', el('span', { class: s.securityCount ? 'gou-sec' : '', text: String(s.securityCount || 0) })],
				['Restart required', s.rebootRequired ? 'Yes' : 'No'], ['Checked', dateTime(s.lastScanAt)]])),
			this.lastApplyCard(d.lastApply)));

		wrap.appendChild(this.packagesView(d, s));

		if (d.history && d.history.length) {
			wrap.appendChild(el('div', { class: 'gou-section-title', text: 'Install history' }));
			var body = el('tbody');
			d.history.forEach(function (h) {
				var r = h.result || {};
				body.appendChild(el('tr', { class: 'gou-clickable', onclick: function () { self.showRun(h.id); } },
					el('td', null, dateTime(h.startedAt)), el('td', null, h.title), el('td', null, h.trigger === 'schedule' ? 'Scheduled' : 'Manual' + (h.user ? ' (' + h.user + ')' : '')),
					el('td', null, badge(OUTCOME, r.outcome || h.status)), el('td', { class: 'gou-num' }, r.installedCount !== undefined ? String(r.installedCount) : '-'),
					el('td', { class: 'gou-sub' }, r.error || '')));
			});
			wrap.appendChild(el('div', { class: 'gou-table-wrap' }, el('table', { class: 'gou-table' },
				el('thead', null, el('tr', null, el('th', { text: 'Started' }), el('th', { text: 'Run' }), el('th', { text: 'Trigger' }), el('th', { text: 'Result' }), el('th', { class: 'gou-num', text: 'Installed' }), el('th', { text: 'Error' }))), body)));
		}
		return wrap;
	};

	App.prototype.lastApplyCard = function (la) {
		var card = el('div', { class: 'gou-card' }, el('h4', { text: 'Last install' }));
		if (!la) { card.appendChild(el('div', { class: 'gou-sub', text: 'No updates have been installed by this plugin yet.' })); return card; }
		card.appendChild(kv([
			['Result', badge(OUTCOME, la.outcome)], ['Finished', dateTime(la.finishedAt)], ['Duration', duration(la.startedAt, la.finishedAt)],
			['Installed', String(la.installedCount || 0)], ['Restarted', la.rebooted ? 'Yes' : 'No'], ['Via', la.method]]));
		if (la.error) card.appendChild(el('div', { class: 'gou-alert gou-alert-bad', style: { marginTop: '8px', marginBottom: 0 } }, la.error));
		var failed = la.failedUpdates || [];
		if (failed.length) {
			card.appendChild(el('div', { class: 'gou-section-title', text: 'Failed updates' }));
			failed.forEach(function (f) { card.appendChild(el('div', { class: 'gou-sub' }, (f.name || f.kb) + ' – ' + (f.result || 'failed') + (f.hresult ? ' (' + f.hresult + ')' : ''))); });
		}
		var errors = la.errors || [];
		if (errors.length || la.logTail) {
			var det = el('details', { class: 'gou-details' }, el('summary', { text: 'Show errors and log output' }));
			if (errors.length) det.appendChild(el('pre', { class: 'gou-pre', text: errors.join('\n') }));
			if (la.logTail) det.appendChild(el('pre', { class: 'gou-pre', text: la.logTail }));
			card.appendChild(det);
		}
		if (la.installed && la.installed.length) {
			var inst = el('details', { class: 'gou-details' }, el('summary', { text: 'Show installed updates' }));
			inst.appendChild(el('pre', { class: 'gou-pre', text: la.installed.join('\n') }));
			card.appendChild(inst);
		}
		return card;
	};

	App.prototype.packagesView = function (d, s) {
		var self = this;
		var pkgs = d.packages || [];
		var wrap = el('div');
		var chosen = {};
		var installSel = this.canWrite ? el('button', { class: 'gou-btn gou-btn-sm', type: 'button', disabled: true, onclick: function () {
			var names = pkgs.filter(function (p, i) { return chosen[i]; }).map(function (p) { return p.updateId || p.name; });
			self.data = self.data || { servers: [s] };
			if (!self.data.servers.some(function (x) { return x.id === s.id; })) self.data.servers.push(s);
			self.applyDialog([s.id], { packages: names });
		} }, 'Install selected') : null;
		var filter = el('input', { class: 'gou-input', type: 'search', placeholder: 'Filter updates…' });
		wrap.appendChild(el('div', { class: 'gou-section-title' }, el('span', null, 'Pending updates ', el('span', { class: 'gou-count', text: pkgs.length })),
			el('div', { class: 'gou-actions' }, filter, installSel)));
		if (!pkgs.length) {
			wrap.appendChild(el('div', { class: 'gou-table-wrap' }, el('div', { class: 'gou-empty', text: s.lastScanAt ? 'No pending updates. ✔' : 'This server has not been checked yet.' })));
			return wrap;
		}
		var windows = s.osType === 'windows';
		var body = el('tbody');
		function draw() {
			clear(body);
			var q = filter.value.trim().toLowerCase();
			pkgs.forEach(function (p, i) {
				if (q && [p.name, p.kb, p.repo, p.available].join(' ').toLowerCase().indexOf(q) < 0) return;
				var cb = self.canWrite ? el('input', { type: 'checkbox', checked: !!chosen[i] }) : null;
				if (cb) cb.addEventListener('change', function () { chosen[i] = cb.checked; installSel.disabled = !Object.keys(chosen).some(function (k) { return chosen[k]; }); });
				body.appendChild(el('tr', null,
					cb ? el('td', { class: 'gou-check' }, cb) : null,
					el('td', null, el('div', { class: p.security ? 'gou-name' : '', text: p.name }), p.security ? el('span', { class: 'gou-badge gou-bad', text: p.severity || 'Security' }) : null),
					windows ? el('td', { class: 'gou-mono', text: p.kb || '-' }) : el('td', { class: 'gou-mono', text: p.current || '-' }),
					windows ? el('td', { text: p.repo || '' }) : el('td', { class: 'gou-mono', text: p.available || '' }),
					el('td', { class: 'gou-sub', text: windows ? (p.sizeBytes ? Math.round(p.sizeBytes / 1048576) + ' MB' : '') : (p.repo || '') })));
			});
		}
		filter.addEventListener('input', draw);
		draw();
		var head = el('tr', null, this.canWrite ? el('th', { class: 'gou-check' }) : null, el('th', { text: windows ? 'Update' : 'Package' }),
			el('th', { text: windows ? 'KB' : 'Installed' }), el('th', { text: windows ? 'Category' : 'Available' }), el('th', { text: windows ? 'Size' : 'Repository' }));
		wrap.appendChild(el('div', { class: 'gou-table-wrap', style: { maxHeight: '420px' } }, el('table', { class: 'gou-table' }, el('thead', null, head), body)));
		if (d.packagesTruncated) wrap.appendChild(el('div', { class: 'gou-help', text: 'Only the first 1000 updates are listed.' }));
		return wrap;
	};

	// ------------------------------------------------------------------ groups
	App.prototype.renderGroups = function () {
		var self = this, groups = this.data.groups || [];
		var wrap = el('div');
		if (!groups.length) {
			wrap.appendChild(el('div', { class: 'gou-table-wrap' }, el('div', { class: 'gou-empty' },
				el('div', { text: 'No update groups yet.' }),
				el('div', { class: 'gou-help', text: 'Group servers that should be updated together, then give the group a maintenance window (for example: second Tuesday of the month at 02:00).' }),
				this.canWrite ? el('div', { style: { marginTop: '12px' } }, el('button', { class: 'gou-btn gou-btn-primary', type: 'button', onclick: function () { self.editGroup(null); } }, '+ Create update group')) : null)));
			return wrap;
		}
		var grid = el('div', { class: 'gou-groups' });
		groups.forEach(function (g) {
			var total = g.memberCount;
			var meter = el('div', { class: 'gou-meter' });
			if (total) {
				var gc = chartColors();
				meter.appendChild(el('span', { style: { width: (100 * g.compliantCount / total) + '%', background: gc.compliant }, title: 'Compliant: ' + g.compliantCount }));
				meter.appendChild(el('span', { style: { width: (100 * g.noncompliantCount / total) + '%', background: gc.noncompliant }, title: 'Updates pending: ' + g.noncompliantCount }));
			}
			var p = g.policy || {};
			var card = el('div', { class: 'gou-group' },
				el('div', { class: 'gou-group-head' },
					el('div', null, el('div', { class: 'gou-group-name', text: g.name }), g.description ? el('div', { class: 'gou-sub', text: g.description }) : null),
					g.windowOpen ? el('span', { class: 'gou-badge gou-info', text: 'Window open' }) : (g.lastRunStatus ? badge(OUTCOME, g.lastRunStatus) : null)),
				el('div', { class: 'gou-group-stats' },
					el('div', null, el('b', { text: g.memberCount }), g.labels && g.labels.length ? 'servers (' + g.labelCount + ' by label)' : 'servers'),
					el('div', null, el('b', { text: total ? Math.round(100 * g.compliantCount / total) + '%' : '-' }), 'compliant'),
					el('div', null, el('b', { class: g.securityCount ? 'gou-sec' : '', text: g.securityCount }), 'security updates'),
					el('div', null, el('b', { class: g.failedCount ? 'gou-sec' : '', text: g.failedCount }), 'failed installs')),
				meter,
				kv([
					g.labels && g.labels.length ? ['Labels', el('span', { class: 'gou-label-list' },
						g.labels.map(function (l) { return el('span', { class: 'gou-chip', text: l }); }).concat(g.labels.length > 1 ? [el('span', { class: 'gou-sub', text: g.labelMatch === 'all' ? 'all required' : 'any' })] : []))] : null,
					['Schedule', describeSchedule(g.schedule)],
					['Next run', g.nextRun ? dateTime(g.nextRun) + ' (' + relTime(g.nextRun) + ')' : '-'],
					['Last run', g.lastRunAt ? el('button', { class: 'gou-link', type: 'button', text: dateTime(g.lastRunAt), onclick: function () { if (g.lastRunId) self.showRun(g.lastRunId); } }) : '-'],
					['Policy', (p.securityOnly ? 'Security only' : 'All updates') + ' · ' + (REBOOT[p.reboot] || REBOOT.ifRequired) + (p.batchSize ? ' · batches of ' + p.batchSize : '') + (p.haltOnFailure ? ' · halt on failure' : '')],
					['Checks', g.schedule && g.schedule.scanIntervalHours !== null && g.schedule.scanIntervalHours !== undefined ? (g.schedule.scanIntervalHours ? 'Every ' + plural(g.schedule.scanIntervalHours, 'hour') : 'Off') : 'Default interval'],
					p.excludes ? ['Excluded', p.excludes] : null,
					g.missingCount ? ['Missing', plural(g.missingCount, 'manually added server') + ' no longer managed'] : null]),
				self.groupMembers(g),
				el('div', { class: 'gou-group-actions' },
					el('button', { class: 'gou-btn gou-btn-sm', type: 'button', onclick: function () { self.state.group = g.id; self.state.status = ''; self.switchTab('servers'); } }, 'View servers'),
					self.canWrite ? el('button', { class: 'gou-btn gou-btn-sm', type: 'button', onclick: function () { self.editGroup(g); } }, 'Edit') : null,
					self.canWrite ? el('button', { class: 'gou-btn gou-btn-sm', type: 'button', disabled: !g.memberCount, onclick: function () { self.groupAction(g, 'scan'); } }, 'Check now') : null,
					self.canWrite ? el('button', { class: 'gou-btn gou-btn-sm gou-btn-primary', type: 'button', disabled: !g.memberCount, onclick: function () { self.groupAction(g, 'run'); } }, 'Install now…') : null,
					self.canWrite ? el('button', { class: 'gou-btn gou-btn-sm gou-btn-danger', type: 'button', onclick: function () { self.groupAction(g, 'delete'); } }, 'Delete') : null));
			grid.appendChild(card);
		});
		wrap.appendChild(grid);
		return wrap;
	};

	// The servers currently in a group, including the ones matched by label.
	App.prototype.groupMembers = function (g) {
		var self = this, LIMIT = 8;
		var members = g.members || [], conflicts = g.conflicts || [];
		this.state.openGroups = this.state.openGroups || {};
		var open = !!this.state.openGroups[g.id];
		var box = el('div', { class: 'gou-members' });
		var head = el('div', { class: 'gou-members-head' }, el('span', { text: 'Servers in this group' }));
		box.appendChild(head);
		if (!members.length) {
			box.appendChild(el('div', { class: 'gou-help', text: g.labels && g.labels.length ? 'No servers have ' + (g.labelMatch === 'all' && g.labels.length > 1 ? 'all of these labels' : (g.labels.length > 1 ? 'any of these labels' : 'this label')) + ' yet.' : 'No servers yet. Edit the group to add servers or labels.' }));
		}
		var list = el('div', { class: 'gou-member-list' });
		(open ? members : members.slice(0, LIMIT)).forEach(function (m) {
			list.appendChild(el('div', { class: 'gou-member' },
				el('button', { class: 'gou-link gou-name', type: 'button', text: m.name, title: 'Show details', onclick: function () { if (self.showServer) self.showServer(m.id); } }),
				el('span', { class: 'gou-member-via', text: m.via === 'label' ? 'label' : 'manual', title: m.via === 'label' ? 'Matched by label: ' + (m.labels || []).join(', ') : 'Added manually' }),
				m.securityCount ? el('span', { class: 'gou-sec gou-sub', text: m.securityCount + ' security' }) : null,
				badge(COMPLIANCE, m.compliance)));
		});
		if (members.length) box.appendChild(list);
		if (members.length > LIMIT) {
			box.appendChild(el('button', { class: 'gou-link', type: 'button', text: open ? 'Show fewer' : 'Show all ' + members.length, onclick: function () { self.state.openGroups[g.id] = !open; self.render(); } }));
		}
		if (conflicts.length) {
			box.appendChild(el('div', { class: 'gou-help', title: conflicts.map(function (c) { return c.name + ' → ' + c.group; }).join('\n'),
				text: plural(conflicts.length, 'other server') + ' with ' + (g.labels.length > 1 ? 'these labels' : 'this label') + ' already ' + (conflicts.length === 1 ? 'belongs' : 'belong') + ' to another group (' +
					conflicts.slice(0, 3).map(function (c) { return c.name + ' in ' + c.group; }).join(', ') + (conflicts.length > 3 ? ', …' : '') + ').' }));
		}
		return box;
	};

	App.prototype.groupAction = function (g, action) {
		var self = this;
		if (action === 'scan') {
			return this.api.post('/api/groups/scan', { groupId: g.id }).then(function (r) { toast(r.msg, 'ok'); self.reload(); }, function (e) { toast(e.message, 'bad'); });
		}
		if (action === 'run') {
			var p = g.policy || {};
			modal('Install updates on ' + g.name, el('div', null,
				el('p', { text: 'Start the group’s update run now, outside its maintenance window, using the group policy:' }),
				el('div', { class: 'gou-preview', text: (p.securityOnly ? 'Security updates only' : 'All updates') + ' · ' + (REBOOT[p.reboot] || REBOOT.ifRequired) +
					(p.batchSize ? ' · batches of ' + p.batchSize : ' · all servers at once') + (p.excludes ? ' · excluding ' + p.excludes : '') }),
				el('p', { class: 'gou-help', text: plural(g.memberCount, 'server') + ' will be updated. Powered-off servers are skipped.' })), [
				{ label: 'Cancel' },
				{ label: 'Install now', primary: true, action: function () {
					return self.api.post('/api/groups/run', { groupId: g.id }).then(function (r) { toast(r.msg, 'ok'); self.reload(); });
				} }]);
			return;
		}
		if (action === 'delete') {
			modal('Delete update group', el('p', { text: 'Delete "' + g.name + '"? Its servers are not changed; they simply stop following this schedule.' }), [
				{ label: 'Cancel' },
				{ label: 'Delete', danger: true, action: function () {
					return self.api.post('/api/groups/delete', { groupId: g.id }).then(function () { toast('Group deleted', 'ok'); self.reload(); });
				} }]);
		}
	};

	App.prototype.editGroup = function (g) {
		var self = this;
		var isNew = !g;
		g = g || { schedule: { applyEnabled: false, frequency: 'weekly', daysOfWeek: ['SUN'], weekOfMonth: '2', offsetDays: 0, time: '02:00', windowMinutes: 240,
			timezone: (Intl.DateTimeFormat().resolvedOptions().timeZone || 'UTC'), scanIntervalHours: null }, policy: { reboot: 'ifRequired', securityOnly: false, haltOnFailure: true, batchSize: 5 }, serverIds: [], labels: [], labelMatch: 'any' };
		var sch = Object.assign({}, g.schedule || {});
		var pol = Object.assign({}, g.policy || {});
		var members = {};
		(g.serverIds || []).forEach(function (id) { members[id] = true; });

		var name = el('input', { class: 'gou-input', type: 'text', value: g.name || '', maxlength: '100', placeholder: 'e.g. Web tier - Production' });
		var desc = el('input', { class: 'gou-input', type: 'text', value: g.description || '', maxlength: '500', placeholder: 'Optional' });

		// labels
		var labels = (g.labels || []).slice();
		var knownLabels = [];
		var labelMatch = select([['any', 'Any of these labels'], ['all', 'All of these labels']], g.labelMatch === 'all' ? 'all' : 'any');
		var listId = 'gou-labels-' + Math.random().toString(36).slice(2, 8);
		var labelList = el('datalist', { id: listId });
		var labelInput = el('input', { class: 'gou-tag-input', type: 'text', list: listId, maxlength: '100', placeholder: 'Type a label and press Enter', 'aria-label': 'Add label' });
		var labelBox = el('div', { class: 'gou-tags' });
		var labelPreview = el('div', { class: 'gou-label-preview' });
		function lower(v) { return String(v || '').trim().toLowerCase(); }
		function addLabel(v) {
			String(v || '').split(',').forEach(function (part) {
				var t = part.trim();
				if (t && t.length <= 100 && labels.length < 20 && !labels.some(function (x) { return lower(x) === lower(t); })) labels.push(t);
			});
			labelInput.value = '';
			drawLabels();
		}
		function drawLabels() {
			Array.prototype.slice.call(labelBox.querySelectorAll('.gou-tag')).forEach(function (n) { n.parentNode.removeChild(n); });
			labels.forEach(function (t, i) {
				var x = el('button', { class: 'gou-tag-x', type: 'button', 'aria-label': 'Remove label ' + t, text: '×', onclick: function () { labels.splice(i, 1); drawLabels(); } });
				labelBox.insertBefore(el('span', { class: 'gou-tag', title: t }, el('span', { text: t }), x), labelInput);
			});
			drawLabelPreview();
		}
		labelInput.addEventListener('keydown', function (e) {
			if (e.key === 'Enter' || e.key === ',' || e.key === 'Tab') {
				if (labelInput.value.trim()) { e.preventDefault(); addLabel(labelInput.value); }
			} else if (e.key === 'Backspace' && !labelInput.value && labels.length) {
				labels.pop(); drawLabels();
			}
		});
		labelInput.addEventListener('change', function () { if (labelInput.value.trim() && knownLabels.some(function (k) { return lower(k) === lower(labelInput.value); })) addLabel(labelInput.value); });
		labelInput.addEventListener('blur', function () { if (labelInput.value.trim()) addLabel(labelInput.value); });
		labelBox.addEventListener('click', function (e) { if (e.target === labelBox) labelInput.focus(); });
		labelBox.appendChild(labelInput);
		labelMatch.addEventListener('change', drawLabelPreview);
		// Mirrors the server rules: manual picks win, then the oldest label group.
		function labelStatus(s) {
			var want = labels.map(lower), have = (s.labels || []).map(lower);
			if (!want.length || !have.length) return null;
			var hit = labelMatch.value === 'all' ? want.every(function (w) { return have.indexOf(w) >= 0; }) : want.some(function (w) { return have.indexOf(w) >= 0; });
			if (!hit) return null;
			if (members[s.id]) return { ok: true, note: 'also picked manually' };
			if (s.groupId && s.groupId !== g.id) {
				var older = !isNew && s.groupVia === 'label' && (s.groupCreatedAt || 0) > (g.createdAt || 0);
				if (s.groupVia === 'manual' || !older) return { ok: false, note: 'stays in ' + s.groupName + (s.groupVia === 'manual' ? ' (added there manually)' : ' (older group with a matching label)') };
				return { ok: true, note: 'moves from ' + s.groupName };
			}
			return { ok: true };
		}
		function drawLabelPreview() {
			clear(labelPreview);
			if (!labels.length) { labelPreview.appendChild(el('div', { class: 'gou-help', text: 'No labels: only the servers picked below are in the group.' })); return; }
			if (!allServers.length) { labelPreview.appendChild(el('div', { class: 'gou-help', text: 'Loading servers…' })); return; }
			var hits = [];
			allServers.forEach(function (s) { var r = labelStatus(s); if (r) hits.push({ s: s, r: r }); });
			var inc = hits.filter(function (h) { return h.r.ok; });
			labelPreview.appendChild(el('div', { class: 'gou-label-preview-head' },
				el('b', { text: plural(inc.length, 'server') }), ' currently ' + (inc.length === 1 ? 'matches' : 'match') + ' these labels' +
				(hits.length > inc.length ? ' (' + (hits.length - inc.length) + ' more already ' + (hits.length - inc.length === 1 ? 'belongs' : 'belong') + ' to another group)' : '') + '.'));
			if (!hits.length) {
				labelPreview.appendChild(el('div', { class: 'gou-help', text: 'Servers are matched by their instance labels or their own labels. New matches join the group automatically.' }));
				return;
			}
			var list = el('div', { class: 'gou-picker gou-picker-sm' });
			hits.forEach(function (h) {
				list.appendChild(el('div', { class: 'gou-picker-row' + (h.r.ok ? '' : ' gou-muted') },
					el('span', { class: 'gou-name', text: h.s.name }),
					el('span', { class: 'gou-sub', text: [h.s.platform, h.s.ip].filter(Boolean).join(' · ') }),
					el('span', { class: 'gou-label-list' }, (h.s.labels || []).map(function (l) { return el('span', { class: 'gou-chip', text: l }); })),
					h.r.note ? el('span', { class: 'gou-sub', text: '(' + h.r.note + ')' }) : null));
			});
			labelPreview.appendChild(list);
		}

		// members
		var memberFilter = el('input', { class: 'gou-input', type: 'search', placeholder: 'Filter servers…' });
		var picker = el('div', { class: 'gou-picker' }, el('div', { class: 'gou-loading', text: 'Loading servers…' }));
		var memberCount = el('span', { class: 'gou-count' });
		var allServers = [];
		function drawPicker() {
			clear(picker);
			var q = memberFilter.value.trim().toLowerCase();
			var shown = allServers.filter(function (s) { return !q || [s.name, s.ip, s.platform, s.groupName].concat(s.labels || []).join(' ').toLowerCase().indexOf(q) >= 0; });
			if (!shown.length) picker.appendChild(el('div', { class: 'gou-empty', text: 'No servers match.' }));
			shown.forEach(function (s) {
				var cb = el('input', { type: 'checkbox', checked: !!members[s.id] });
				var other = s.groupId && s.groupId !== g.id ? el('span', { class: 'gou-sub', text: '(in ' + s.groupName + ' – will move)' }) : null;
				var tags = (s.labels || []).length ? el('span', { class: 'gou-label-list' }, s.labels.map(function (l) { return el('span', { class: 'gou-chip', text: l }); })) : null;
				var row = el('label', { class: 'gou-picker-row' }, cb, el('span', { class: 'gou-name', text: s.name }),
					el('span', { class: 'gou-sub', text: [s.platform, s.ip].filter(Boolean).join(' · ') }), tags, other);
				cb.addEventListener('change', function () { members[s.id] = cb.checked; countMembers(); drawLabelPreview(); });
				picker.appendChild(row);
			});
		}
		function countMembers() { memberCount.textContent = Object.keys(members).filter(function (k) { return members[k]; }).length; }
		memberFilter.addEventListener('input', drawPicker);
		countMembers();
		this.api.get('/api/servers').then(function (r) {
			allServers = r.servers || [];
			knownLabels = r.labels || [];
			clear(labelList);
			knownLabels.forEach(function (l) { labelList.appendChild(el('option', { value: l })); });
			drawPicker(); drawLabelPreview();
		}, function (e) { clear(picker).appendChild(el('div', { class: 'gou-alert gou-alert-bad', text: e.message })); });
		drawLabels();
		var selectAll = el('button', { class: 'gou-link', type: 'button', text: 'Select shown', onclick: function () {
			var q = memberFilter.value.trim().toLowerCase();
			allServers.forEach(function (s) { if (!q || [s.name, s.ip, s.platform, s.groupName].concat(s.labels || []).join(' ').toLowerCase().indexOf(q) >= 0) members[s.id] = true; });
			drawPicker(); countMembers(); drawLabelPreview();
		} });
		var clearAll = el('button', { class: 'gou-link', type: 'button', text: 'Clear', onclick: function () { members = {}; drawPicker(); countMembers(); drawLabelPreview(); } });

		// checks
		var interval = el('input', { class: 'gou-input', type: 'number', min: '0', max: '2160', placeholder: 'Default (' + ((this.data.settings || {}).scanIntervalHours || 24) + ')',
			value: sch.scanIntervalHours === null || sch.scanIntervalHours === undefined ? '' : String(sch.scanIntervalHours) });

		// schedule
		var enabled = checkbox('Install updates automatically in a maintenance window', !!sch.applyEnabled);
		var freq = select([['weekly', 'Weekly'], ['monthly', 'Monthly']], sch.frequency || 'weekly');
		var days = {};
		(sch.daysOfWeek || []).forEach(function (d) { days[d] = true; });
		var dayBox = el('div', { class: 'gou-days' });
		DAY_KEYS.forEach(function (k) {
			var b = el('span', { class: 'gou-day' + (days[k] ? ' gou-on' : ''), role: 'button', tabindex: '0', text: DAY_NAMES[k] });
			var toggle = function () {
				if (freq.value === 'monthly') { days = {}; Array.prototype.forEach.call(dayBox.children, function (c) { c.classList.remove('gou-on'); }); }
				days[k] = !days[k]; b.classList.toggle('gou-on', days[k]); preview();
			};
			b.addEventListener('click', toggle);
			b.addEventListener('keydown', function (e) { if (e.key === ' ' || e.key === 'Enter') { e.preventDefault(); toggle(); } });
			dayBox.appendChild(b);
		});
		var week = select([['1', 'First'], ['2', 'Second'], ['3', 'Third'], ['4', 'Fourth'], ['last', 'Last']], sch.weekOfMonth || '2');
		var offset = el('input', { class: 'gou-input', type: 'number', min: '0', max: '27', value: String(sch.offsetDays || 0) });
		var time = el('input', { class: 'gou-input', type: 'time', value: sch.time || '02:00' });
		var zones = (this.data.timezones || ['UTC']).slice();
		var browserZone = Intl.DateTimeFormat().resolvedOptions().timeZone;
		[sch.timezone, browserZone].forEach(function (z) { if (z && zones.indexOf(z) < 0) zones.unshift(z); });
		var tz = select(zones.map(function (z) { return [z, z]; }), sch.timezone || browserZone || 'UTC');
		var windowMin = el('input', { class: 'gou-input', type: 'number', min: '15', max: '1440', value: String(sch.windowMinutes || 240) });
		var monthlyRow = el('div', { class: 'gou-form-cols' },
			formRow('Week of month', week), formRow('Days after', offset, 'e.g. Second Tuesday + 3 days'));
		var previewBox = el('div', { class: 'gou-preview' });
		function current() {
			return { applyEnabled: enabled.input.checked, frequency: freq.value, daysOfWeek: DAY_KEYS.filter(function (k) { return days[k]; }),
				weekOfMonth: week.value, offsetDays: Number(offset.value || 0), time: time.value || '02:00', timezone: tz.value, windowMinutes: Number(windowMin.value || 240),
				scanIntervalHours: interval.value === '' ? null : Number(interval.value) };
		}
		function preview() {
			monthlyRow.style.display = freq.value === 'monthly' ? '' : 'none';
			previewBox.textContent = describeSchedule(current());
		}
		[freq, week, offset, time, tz, windowMin].forEach(function (i) { i.addEventListener('change', preview); i.addEventListener('input', preview); });
		enabled.input.addEventListener('change', preview);
		freq.addEventListener('change', function () {
			if (freq.value === 'monthly') {
				var first = DAY_KEYS.filter(function (k) { return days[k]; })[0] || 'TUE';
				days = {}; days[first] = true;
				Array.prototype.forEach.call(dayBox.children, function (c, i) { c.classList.toggle('gou-on', DAY_KEYS[i] === first); });
			}
			preview();
		});
		preview();

		// policy
		var secOnly = checkbox('Security updates only', !!pol.securityOnly);
		var reboot = select([['ifRequired', REBOOT.ifRequired], ['always', REBOOT.always], ['never', REBOOT.never]], pol.reboot || 'ifRequired');
		var excludes = el('input', { class: 'gou-input', type: 'text', value: pol.excludes || '', placeholder: 'kernel*, docker-ce, KB5034441' });
		var batch = el('input', { class: 'gou-input', type: 'number', min: '1', max: '500', value: pol.batchSize ? String(pol.batchSize) : '', placeholder: 'All at once' });
		var halt = checkbox('Stop the run if a batch has a failure', !!pol.haltOnFailure);

		var body = el('div', { class: 'gou-form' },
			el('div', { class: 'gou-form-cols' }, formRow('Name', name), formRow('Description', desc)),
			el('fieldset', { class: 'gou-fieldset' }, el('legend', { text: 'Morpheus labels' }),
				el('div', { class: 'gou-help', text: 'Include every server whose instance (or the server itself) has these labels. Servers labelled later join automatically.' }),
				el('div', { class: 'gou-form-cols gou-label-cols' }, formRow('Labels', el('div', null, labelBox, labelList)), formRow('Match', labelMatch)),
				labelPreview),
			el('fieldset', { class: 'gou-fieldset' }, el('legend', null, 'Servers picked manually ', memberCount),
				el('div', { class: 'gou-toolbar' }, memberFilter, el('span', { class: 'gou-spacer' }), selectAll, clearAll),
				picker, el('div', { class: 'gou-help', text: 'Use labels, manual picks or both. A server belongs to one update group: a manual pick moves it here from any other group, and a server matched only by labels goes to the oldest matching group.' })),
			el('fieldset', { class: 'gou-fieldset' }, el('legend', { text: 'Update checks' }),
				formRow('Check interval (hours)', interval, 'Leave blank for the plugin default. 0 turns automatic checks off for this group.')),
			el('fieldset', { class: 'gou-fieldset' }, el('legend', { text: 'Install schedule' }),
				enabled.node,
				el('div', { class: 'gou-form-cols' }, formRow('Frequency', freq), formRow('Start time', time), formRow('Time zone', tz), formRow('Window (minutes)', windowMin, 'No new servers start after the window closes.')),
				formRow('Day(s)', dayBox), monthlyRow, previewBox),
			el('fieldset', { class: 'gou-fieldset' }, el('legend', { text: 'Install policy' }),
				el('div', { class: 'gou-form-cols' }, formRow('Scope', secOnly.node), formRow('Restart', reboot), formRow('Batch size', batch, 'Servers updated at the same time (rolling).')),
				formRow('Exclude', excludes, 'Package names/globs (Linux) or KB numbers / title words (Windows), comma separated.'),
				halt.node));

		modal(isNew ? 'New update group' : 'Edit ' + g.name, body, [
			{ label: 'Cancel' },
			{ label: isNew ? 'Create group' : 'Save', primary: true, action: function () {
				var payload = {
					group: {
						id: g.id || null, name: name.value, description: desc.value,
						serverIds: Object.keys(members).filter(function (k) { return members[k]; }).map(Number),
						labels: labels.concat(labelInput.value.trim() ? [labelInput.value.trim()] : []), labelMatch: labelMatch.value,
						schedule: current(),
						policy: { securityOnly: secOnly.input.checked, reboot: reboot.value, excludes: excludes.value, batchSize: batch.value || null, haltOnFailure: halt.input.checked }
					}
				};
				return self.api.post('/api/groups/save', payload).then(function (r) {
					toast((isNew ? 'Group created' : 'Group saved') + (r.moved && r.moved.length ? ' – moved ' + r.moved.join(', ') : ''), 'ok');
					self.state.tab = 'groups';
					self.reload();
				});
			} }
		], { wide: true });
	};

	// ------------------------------------------------------------------ insights (charts)
	var STATE_ORDER = ['compliant', 'noncompliant', 'stale', 'error', 'unknown'];
	var STATE_LABEL = { compliant: 'Compliant', noncompliant: 'Updates pending', stale: 'Stale', error: 'Check failed', unknown: 'Not checked' };
	var SVGNS = 'http://www.w3.org/2000/svg';

	// Status steps from the validated palette; the neutral states are grays on purpose (they mean "no answer yet").
	function chartColors() {
		var dark = isDarkTheme();
		return {
			compliant: '#0aac23', noncompliant: '#fbb315', stale: dark ? '#a3acb8' : '#8a94a3', error: '#dc3c3d', unknown: dark ? '#6b7179' : '#c2c2c2',
			line: dark ? '#338ced' : '#257de0', grid: dark ? '#303030' : '#e7e7e7', axis: dark ? '#474747' : '#c2c2c2',
			ink2: dark ? '#a0a6ad' : '#6b7380', surface: pageSurface(dark)
		};
	}
	function pageSurface(dark) {
		var node = HDOC.body;
		try {
			var bg = HOST.getComputedStyle(node).backgroundColor;
			if (bg && !/rgba\(0, 0, 0, 0\)|transparent/.test(bg)) return bg;
		} catch (e) { }
		return dark ? '#191919' : '#ffffff';
	}
	function s(tag, attrs) {
		var n = document.createElementNS(SVGNS, tag);
		Object.keys(attrs || {}).forEach(function (k) { n.setAttribute(k, attrs[k]); });
		return n;
	}
	function shortDate(iso) {
		var d = new Date(iso + 'T12:00:00Z');
		try { return d.toLocaleDateString(undefined, { month: 'short', day: 'numeric' }); } catch (e) { return iso; }
	}
	function tooltip() {
		var t = document.querySelector('.gou-tip');
		if (!t) { t = el('div', { class: 'gou-tip', role: 'tooltip' }); document.body.appendChild(t); }
		return t;
	}
	function showTip(evt, valueText, labelText) {
		var t = tooltip();
		clear(t).appendChild(el('strong', { text: valueText }));
		t.appendChild(el('div', { text: labelText }));
		t.classList.toggle('gou-dark', isDarkTheme());
		t.style.display = 'block';
		var x = evt.clientX + 14, y = evt.clientY + 14;
		var w = t.offsetWidth, h = t.offsetHeight;
		if (x + w > window.innerWidth - 8) x = evt.clientX - w - 14;
		if (y + h > window.innerHeight - 8) y = evt.clientY - h - 14;
		t.style.left = x + 'px';
		t.style.top = y + 'px';
	}
	function hideTip() { var t = document.querySelector('.gou-tip'); if (t) t.style.display = 'none'; }

	/** Single-series line chart with area wash, end dot, crosshair and tooltip. */
	function lineChart(points, cfg) {
		var c = chartColors();
		var W = 640, H = 220, m = { l: 44, r: 18, t: 14, b: 28 };
		var iw = W - m.l - m.r, ih = H - m.t - m.b;
		var maxV = cfg.max !== undefined ? cfg.max : Math.max(1, Math.max.apply(null, points.map(function (p) { return p.v; })));
		if (cfg.max === undefined) {
			// Four even gridline steps of 1, 2, 2.5 or 5 x 10^n so every tick label is a round number.
			var raw = Math.max(1, maxV / 4), mag = Math.pow(10, Math.floor(Math.log10(raw)));
			var step = [1, 2, 2.5, 5, 10].map(function (f) { return f * mag; }).filter(function (v) { return v >= raw && (v >= 1 && v % 1 === 0); })[0] || Math.ceil(raw);
			maxV = step * 4;
		}
		var n = points.length;
		var X = function (i) { return m.l + (n <= 1 ? iw / 2 : (iw * i) / (n - 1)); };
		var Y = function (v) { return m.t + ih - (ih * v) / maxV; };
		var root = s('svg', { viewBox: '0 0 ' + W + ' ' + H, class: 'gou-chart', role: 'img', 'aria-label': cfg.title });
		for (var g = 0; g <= 4; g++) {
			var gv = (maxV * g) / 4, gy = Y(gv);
			root.appendChild(s('line', { x1: m.l, x2: W - m.r, y1: gy, y2: gy, stroke: g === 0 ? c.axis : c.grid, 'stroke-width': 1 }));
			var lbl = s('text', { x: m.l - 8, y: gy + 4, 'text-anchor': 'end', class: 'gou-axis-label', fill: c.ink2 });
			lbl.textContent = cfg.format(Math.round(gv));
			root.appendChild(lbl);
		}
		var ticks = n <= 1 ? [0] : (n === 2 ? [0, 1] : [0, Math.floor((n - 1) / 2), n - 1]);
		ticks.forEach(function (i, k) {
			var t = s('text', { x: X(i), y: H - 8, 'text-anchor': n <= 1 ? 'middle' : (k === 0 ? 'start' : (i === n - 1 ? 'end' : 'middle')), class: 'gou-axis-label', fill: c.ink2 });
			t.textContent = shortDate(points[i].date);
			root.appendChild(t);
		});
		if (n > 1) {
			var d = points.map(function (p, i) { return (i ? 'L' : 'M') + X(i).toFixed(1) + ' ' + Y(p.v).toFixed(1); }).join(' ');
			root.appendChild(s('path', { d: d + ' L' + X(n - 1).toFixed(1) + ' ' + Y(0) + ' L' + X(0).toFixed(1) + ' ' + Y(0) + ' Z', fill: c.line, 'fill-opacity': 0.1, stroke: 'none' }));
			root.appendChild(s('path', { d: d, fill: 'none', stroke: c.line, 'stroke-width': 2, 'stroke-linejoin': 'round', 'stroke-linecap': 'round' }));
		}
		var last = points[n - 1];
		root.appendChild(s('circle', { cx: X(n - 1), cy: Y(last.v), r: 4, fill: c.line, stroke: c.surface, 'stroke-width': 2 }));
		var cross = s('line', { y1: m.t, y2: m.t + ih, stroke: c.axis, 'stroke-width': 1, visibility: 'hidden' });
		var hover = s('circle', { r: 4, fill: c.line, stroke: c.surface, 'stroke-width': 2, visibility: 'hidden' });
		root.appendChild(cross);
		root.appendChild(hover);
		var hit = s('rect', { x: m.l - 10, y: 0, width: iw + 20, height: H, fill: 'transparent', tabindex: '0', 'aria-label': cfg.title + ' - use arrow keys to read values' });
		var focusIdx = n - 1;
		var showAt = function (i, evt) {
			var p = points[i];
			cross.setAttribute('x1', X(i)); cross.setAttribute('x2', X(i)); cross.setAttribute('visibility', 'visible');
			hover.setAttribute('cx', X(i)); hover.setAttribute('cy', Y(p.v)); hover.setAttribute('visibility', 'visible');
			var r = root.getBoundingClientRect();
			var e = evt && evt.clientX !== undefined ? evt : { clientX: r.left + (X(i) / W) * r.width, clientY: r.top + (Y(p.v) / H) * r.height };
			showTip(e, cfg.format(p.v), shortDate(p.date) + (p.note ? ' · ' + p.note : ''));
		};
		var hideAll = function () { cross.setAttribute('visibility', 'hidden'); hover.setAttribute('visibility', 'hidden'); hideTip(); };
		hit.addEventListener('pointermove', function (evt) {
			var r = root.getBoundingClientRect();
			var vx = ((evt.clientX - r.left) / r.width) * W;
			var i = n <= 1 ? 0 : Math.max(0, Math.min(n - 1, Math.round(((vx - m.l) / iw) * (n - 1))));
			focusIdx = i;
			showAt(i, evt);
		});
		hit.addEventListener('pointerleave', hideAll);
		hit.addEventListener('blur', hideAll);
		hit.addEventListener('focus', function () { showAt(focusIdx); });
		hit.addEventListener('keydown', function (e) {
			if (e.key === 'ArrowLeft') { focusIdx = Math.max(0, focusIdx - 1); showAt(focusIdx); e.preventDefault(); }
			if (e.key === 'ArrowRight') { focusIdx = Math.min(n - 1, focusIdx + 1); showAt(focusIdx); e.preventDefault(); }
		});
		root.appendChild(hit);
		return root;
	}

	/** Horizontal segmented bar (one whole split into compliance states) with per-segment tooltips. */
	function stateBar(row, total) {
		var c = chartColors();
		var bar = el('div', { class: 'gou-seg', role: 'img', 'aria-label': STATE_ORDER.filter(function (k) { return row[k]; }).map(function (k) { return STATE_LABEL[k] + ' ' + row[k]; }).join(', ') });
		STATE_ORDER.forEach(function (k) {
			var v = row[k] || 0;
			if (!v || !total) return;
			var seg = el('span', { class: 'gou-seg-part' });
			seg.style.flexGrow = String(v);
			seg.style.background = c[k];
			seg.addEventListener('pointermove', function (evt) { showTip(evt, v + ' of ' + total + ' (' + Math.round(100 * v / total) + '%)', STATE_LABEL[k]); });
			seg.addEventListener('pointerleave', hideTip);
			bar.appendChild(seg);
		});
		return bar;
	}

	function stateLegend() {
		var c = chartColors();
		return el('div', { class: 'gou-legend' }, STATE_ORDER.map(function (k) {
			var sw = el('span', { class: 'gou-swatch' });
			sw.style.background = c[k];
			return el('span', null, sw, STATE_LABEL[k]);
		}));
	}

	App.prototype.loadTrend = function () {
		var self = this, st = this.state;
		var days = st.trendDays;
		st.trendLoading = true;
		st.trendRequested = days;
		return this.api.get('/api/trends', { days: days }).then(function (t) {
			if (st.trendRequested !== days) return; // a newer range was picked meanwhile
			st.trend = t; st.trendLoading = false; st.trendError = null;
			if (st.tab === 'insights') self.render();
		}, function (e) {
			if (st.trendRequested !== days) return;
			st.trendLoading = false; st.trendError = e.message;
			if (st.tab === 'insights') self.render();
		});
	};

	App.prototype.renderInsights = function () {
		var self = this, st = this.state, d = this.data, ins = d.insights || {};
		var wrap = el('div', { class: 'gou-insights' });
		if (!st.trendLoading && !st.trendError && st.trendRequested !== st.trendDays) this.loadTrend();

		// filters: one row above the charts
		var ranges = [[30, '30 days'], [90, '90 days'], [180, '6 months'], [365, '1 year']];
		var rangeBox = el('div', { class: 'gou-range', role: 'group', 'aria-label': 'Time range' }, ranges.map(function (r) {
			return el('button', { type: 'button', class: 'gou-range-btn' + (st.trendDays === r[0] ? ' gou-on' : ''), 'aria-pressed': String(st.trendDays === r[0]),
				onclick: function () { if (st.trendDays === r[0]) return; st.trendDays = r[0]; st.trendError = null; self.loadTrend(); self.render(); } }, r[1]);
		}));
		var groupsInTrend = (st.trend && st.trend.groups) || [];
		var groupSel = select([['', 'All servers']].concat(groupsInTrend.map(function (g) { return [String(g.id), g.name]; })), st.trendGroup);
		groupSel.addEventListener('change', function () { st.trendGroup = groupSel.value; self.render(); });
		wrap.appendChild(el('div', { class: 'gou-toolbar' }, rangeBox, el('span', { class: 'gou-help', text: 'Compliance trend for' }), groupSel));

		// trend charts
		var trendRow = el('div', { class: 'gou-chart-grid' });
		if (st.trendError) {
			trendRow.appendChild(el('div', { class: 'gou-alert gou-alert-bad', text: 'Could not load the trend: ' + st.trendError }));
		} else if (!st.trend) {
			trendRow.appendChild(el('div', { class: 'gou-card gou-loading', text: 'Loading trend…' }));
		} else {
			var pts = st.trend.points || [];
			var compliancePts, title;
			if (st.trendGroup) {
				var gs = groupsInTrend.filter(function (g) { return String(g.id) === st.trendGroup; })[0];
				title = 'Compliance – ' + (gs ? gs.name : 'group');
				compliancePts = (gs ? gs.points : []).map(function (p) { return { date: p.date, v: p.compliancePercent || 0, note: p.compliant + ' of ' + p.total + ' compliant' }; });
			} else {
				title = 'Compliance – all servers';
				compliancePts = pts.map(function (p) { return { date: p.date, v: p.compliancePercent || 0, note: p.compliant + ' of ' + p.total + ' compliant' }; });
			}
			var securityPts = pts.map(function (p) { return { date: p.date, v: p.securityServers || 0, note: (p.securityUpdates || 0) + ' updates outstanding' }; });
			trendRow.appendChild(this.chartCard('compliance', title, compliancePts, { max: 100, format: function (v) { return v + '%'; } }));
			trendRow.appendChild(this.chartCard('security', 'Servers with pending security updates', securityPts, { format: function (v) { return String(v); } }));
		}
		wrap.appendChild(trendRow);

		// breakdowns
		wrap.appendChild(el('div', { class: 'gou-section-title' }, el('span', { text: 'Compliance breakdown' }), stateLegend()));
		var grid = el('div', { class: 'gou-chart-grid' });
		grid.appendChild(this.breakdownCard('By operating system', ins.byOs || [], function (b) { st.q = b.key; st.status = ''; st.group = ''; self.switchTab('servers'); }));
		grid.appendChild(this.breakdownCard('By update group', ins.byGroup || [], function (b) { st.group = b.groupId || ''; st.q = ''; st.status = ''; self.switchTab('servers'); }));
		grid.appendChild(this.breakdownCard('By cloud', ins.byCloud || [], function (b) { st.q = b.key === 'No cloud' ? '' : b.key; st.status = ''; st.group = ''; self.switchTab('servers'); }));
		grid.appendChild(this.bucketCard(ins.securityBuckets || []));
		wrap.appendChild(grid);
		return wrap;
	};

	App.prototype.chartCard = function (key, title, points, cfg) {
		var st = this.state, self = this;
		var card = el('div', { class: 'gou-card gou-chart-card' });
		var showTable = !!st.showTables[key];
		var toggle = el('button', { class: 'gou-link', type: 'button', text: showTable ? 'Show chart' : 'Show table',
			onclick: function () { st.showTables[key] = !showTable; self.render(); } });
		card.appendChild(el('div', { class: 'gou-chart-head' }, el('h4', { text: title }), toggle));
		if (!points.length) {
			card.appendChild(el('div', { class: 'gou-empty', text: 'No data for this range yet.' }));
			return card;
		}
		var last = points[points.length - 1];
		card.appendChild(el('div', { class: 'gou-chart-now' }, el('b', { text: cfg.format(last.v) }), ' ', el('span', { class: 'gou-sub', text: 'latest · ' + (last.note || '') })));
		if (showTable) {
			var body = el('tbody');
			points.slice().reverse().forEach(function (p) { body.appendChild(el('tr', null, el('td', { text: p.date }), el('td', { class: 'gou-num', text: cfg.format(p.v) }), el('td', { class: 'gou-sub', text: p.note || '' }))); });
			card.appendChild(el('div', { class: 'gou-table-wrap', style: { maxHeight: '220px' } }, el('table', { class: 'gou-table' }, el('thead', null, el('tr', null, el('th', { text: 'Date (UTC)' }), el('th', { class: 'gou-num', text: 'Value' }), el('th', { text: '' }))), body)));
		} else {
			card.appendChild(lineChart(points, { title: title, max: cfg.max, format: cfg.format }));
			if (points.length < 2) card.appendChild(el('div', { class: 'gou-help', text: 'The trend builds up over time: one point is recorded per day.' }));
		}
		return card;
	};

	App.prototype.breakdownCard = function (title, rows, onPick) {
		var card = el('div', { class: 'gou-card gou-chart-card' }, el('div', { class: 'gou-chart-head' }, el('h4', { text: title })));
		if (!rows.length) { card.appendChild(el('div', { class: 'gou-empty', text: 'No servers yet.' })); return card; }
		var body = el('tbody');
		rows.slice(0, 12).forEach(function (b) {
			body.appendChild(el('tr', { class: 'gou-clickable', title: 'Show these servers', onclick: function () { hideTip(); onPick(b); } },
				el('td', { class: 'gou-bd-name', text: b.key }),
				el('td', { class: 'gou-bd-bar' }, stateBar(b, b.total)),
				el('td', { class: 'gou-num', text: b.compliancePercent + '%' }),
				el('td', { class: 'gou-num gou-sub', text: String(b.total) })));
		});
		card.appendChild(el('table', { class: 'gou-table gou-bd-table' },
			el('thead', null, el('tr', null, el('th', { text: 'Name' }), el('th', { text: 'Servers by status' }), el('th', { class: 'gou-num', text: 'Compliant' }), el('th', { class: 'gou-num', text: 'Total' }))), body));
		if (rows.length > 12) card.appendChild(el('div', { class: 'gou-help', text: (rows.length - 12) + ' more not shown – see the Guest OS Patch Compliance report for all.' }));
		return card;
	};

	App.prototype.bucketCard = function (buckets) {
		var c = chartColors();
		var card = el('div', { class: 'gou-card gou-chart-card' }, el('div', { class: 'gou-chart-head' }, el('h4', { text: 'Pending security updates per server' })));
		var max = Math.max(1, Math.max.apply(null, buckets.map(function (b) { return b.servers; }).concat([0])));
		var body = el('tbody');
		buckets.forEach(function (b) {
			var bar = el('span', { class: 'gou-hbar' });
			bar.style.width = (100 * b.servers / max) + '%';
			bar.style.background = c.line;
			if (!b.servers) bar.style.display = 'none';
			bar.addEventListener('pointermove', function (evt) { showTip(evt, b.servers + ' server' + (b.servers === 1 ? '' : 's'), b.label + ' security updates pending'); });
			bar.addEventListener('pointerleave', hideTip);
			body.appendChild(el('tr', null, el('td', { class: 'gou-bd-name', text: b.label }), el('td', { class: 'gou-bd-bar' }, el('div', { class: 'gou-hbar-track' }, bar)), el('td', { class: 'gou-num', text: String(b.servers) })));
		});
		card.appendChild(el('table', { class: 'gou-table gou-bd-table' },
			el('thead', null, el('tr', null, el('th', { text: 'Security updates' }), el('th', { text: 'Servers' }), el('th', { class: 'gou-num', text: 'Count' }))), body));
		card.appendChild(el('div', { class: 'gou-help', text: 'Checked servers only.' }));
		return card;
	};

	// ------------------------------------------------------------------ history
	App.prototype.renderHistory = function () {
		var self = this, rows = this.state.history;
		if (rows === null) return el('div', { class: 'gou-loading', text: 'Loading history…' });
		if (!rows.length) return el('div', { class: 'gou-table-wrap' }, el('div', { class: 'gou-empty', text: 'No update runs yet.' }));
		var body = el('tbody');
		rows.forEach(function (h) {
			body.appendChild(el('tr', { class: 'gou-clickable', onclick: function () { self.showRun(h.id); } },
				el('td', null, el('div', { text: dateTime(h.startedAt) }), el('div', { class: 'gou-sub', text: relTime(h.startedAt) })),
				el('td', null, el('div', { class: 'gou-name', text: h.title }), el('div', { class: 'gou-sub', text: h.options ? (h.options.securityOnly ? 'Security only' : 'All updates') + ' · ' + (REBOOT[h.options.reboot] || '') : '' })),
				el('td', null, h.trigger === 'schedule' ? 'Scheduled' : 'Manual', el('div', { class: 'gou-sub', text: h.user || '' })),
				el('td', null, h.status === 'running' ? el('span', { class: 'gou-badge gou-badge-plain gou-info' }, el('span', { class: 'gou-spin' }), ' Running') : badge(OUTCOME, h.status)),
				el('td', { class: 'gou-num' }, h.doneCount + ' / ' + h.serverCount),
				el('td', null, el('span', { class: 'gou-sub', text: h.successCount + ' ok · ' + h.failedCount + ' failed · ' + h.skippedCount + ' skipped' })),
				el('td', null, duration(h.startedAt, h.finishedAt))));
		});
		return el('div', { class: 'gou-table-wrap' }, el('table', { class: 'gou-table' },
			el('thead', null, el('tr', null, ['Started', 'Run', 'Trigger', 'Status', 'Servers', 'Results', 'Duration'].map(function (t, i) { return el('th', { class: i === 4 ? 'gou-num' : '', text: t }); }))), body));
	};

	App.prototype.showRun = function (runId) {
		var self = this;
		var m = modal('Update run', el('div', { class: 'gou-loading', text: 'Loading…' }), [{ label: 'Close' }], { wide: true });
		this.api.get('/api/run', { runId: runId }).then(function (r) {
			var run = r.run;
			var dialogTitle = m.body.parentNode.querySelector('h3');
			if (dialogTitle) dialogTitle.textContent = run.title;
			var o = run.options || {};
			var body = clear(m.body);
			body.appendChild(el('div', { class: 'gou-grid' },
				el('div', { class: 'gou-card' }, el('h4', { text: 'Run' }), kv([
					['Status', run.status === 'running' ? 'Running' : badge(OUTCOME, run.status)], ['Started', dateTime(run.startedAt)], ['Finished', dateTime(run.finishedAt)],
					['Duration', duration(run.startedAt, run.finishedAt)], ['Trigger', (run.trigger === 'schedule' ? 'Scheduled' : 'Manual') + (run.user ? ' by ' + run.user : '')]])),
				el('div', { class: 'gou-card' }, el('h4', { text: 'Options' }), kv([
					['Scope', o.securityOnly ? 'Security updates only' : 'All updates'], ['Restart', REBOOT[o.reboot] || o.reboot],
					['Excluded', (o.excludes || []).join(', ')], ['Selected updates', (o.packages || []).length ? (o.packages || []).length + ' selected' : null],
					['Batch size', o.batchSize || 'All at once'], ['Halt on failure', o.haltOnFailure ? 'Yes' : 'No']]))));
			if (run.haltReason) body.appendChild(el('div', { class: 'gou-alert gou-alert-warn', text: run.haltReason }));
			if (run.poweredOff && run.poweredOff.length) body.appendChild(el('div', { class: 'gou-alert gou-alert-warn', text: 'Skipped (powered off): ' + run.poweredOff.join(', ') }));
			var results = run.results || [];
			var tbody = el('tbody');
			results.forEach(function (x) {
				var detail = el('td', null);
				if (x.error) detail.appendChild(el('div', { class: 'gou-sec', text: x.error }));
				(x.failedUpdates || []).forEach(function (f) { detail.appendChild(el('div', { class: 'gou-sub', text: (f.name || f.kb) + ' – ' + (f.result || 'failed') + (f.hresult ? ' (' + f.hresult + ')' : '') })); });
				if (x.errors && x.errors.length) {
					var det = el('details', { class: 'gou-details' }, el('summary', { text: plural(x.errors.length, 'error line') }));
					det.appendChild(el('pre', { class: 'gou-pre', text: x.errors.join('\n') }));
					detail.appendChild(det);
				}
				if (x.installed && x.installed.length) {
					var inst = el('details', { class: 'gou-details' }, el('summary', { text: plural(x.installed.length, 'update') + ' installed' }));
					inst.appendChild(el('pre', { class: 'gou-pre', text: x.installed.join('\n') }));
					detail.appendChild(inst);
				}
				tbody.appendChild(el('tr', null,
					el('td', null, el('button', { class: 'gou-link', type: 'button', text: x.serverName || String(x.serverId), onclick: function () { m.close(); self.showServer(x.serverId); } })),
					el('td', null, badge(OUTCOME, x.outcome)),
					el('td', { class: 'gou-num' }, x.installedCount !== undefined ? String(x.installedCount) : '-'),
					el('td', null, x.rebooted ? 'Yes' : 'No'),
					el('td', null, el('span', { class: 'gou-sub', text: x.method || '' })),
					el('td', null, duration(x.startedAt, x.finishedAt)),
					detail));
			});
			if (run.status === 'running' && results.length < run.serverCount) {
				tbody.appendChild(el('tr', null, el('td', { colspan: '7', class: 'gou-sub' }, el('span', { class: 'gou-spin' }), ' ' + (run.serverCount - results.length) + ' server(s) still in progress…')));
			}
			body.appendChild(el('div', { class: 'gou-table-wrap' }, el('table', { class: 'gou-table' },
				el('thead', null, el('tr', null, ['Server', 'Result', 'Installed', 'Restarted', 'Via', 'Duration', 'Details'].map(function (t, i) { return el('th', { class: i === 2 ? 'gou-num' : '', text: t }); }))),
				tbody)));
		}, function (e) { clear(m.body).appendChild(el('div', { class: 'gou-alert gou-alert-bad', text: e.message })); });
	};

	// ------------------------------------------------------------------ bootstrap
	function setupEmbedding() {
		if (!EMBEDDED) return;
		try {
			// Dialogs and toasts are attached to the Morpheus page, so it needs the plugin styles once.
			if (!HDOC.getElementById('gou-host-styles')) {
				var css = Array.prototype.map.call(document.querySelectorAll('style'), function (st) { return st.textContent; })
					.filter(function (t) { return t.indexOf('.gou-app') >= 0; }).join('\n');
				var style = HDOC.createElement('style');
				style.id = 'gou-host-styles';
				style.textContent = css;
				HDOC.head.appendChild(style);
			}
			var hs = HOST.getComputedStyle(HDOC.body);
			document.body.style.color = hs.color;
			document.body.style.fontFamily = hs.fontFamily;
			document.documentElement.classList.toggle('gou-dark', isDarkTheme());
		} catch (e) { }
		var frame = window.frameElement;
		// Measure the body, not the document: the document is never shorter than the iframe itself.
		var fit = function () {
			var h = Math.ceil(document.body.getBoundingClientRect().height);
			if (frame && h > 0 && Math.abs(frame.offsetHeight - h) > 1) frame.style.height = h + 'px';
		};
		if (window.ResizeObserver) new ResizeObserver(fit).observe(document.body);
		setInterval(fit, 1000);
		fit();
	}

	function mountAll() {
		var nodes = document.querySelectorAll('.gou-app:not([data-gou-mounted])');
		Array.prototype.forEach.call(nodes, function (node) {
			node.setAttribute('data-gou-mounted', '1');
			new App(node).start();
		});
	}

	window.GuestOsUpdates = { version: VERSION, mountAll: mountAll, App: App, _describeSchedule: describeSchedule };
	var start = function () { setupEmbedding(); mountAll(); };
	if (document.readyState === 'loading') document.addEventListener('DOMContentLoaded', start);
	else start();
})();
