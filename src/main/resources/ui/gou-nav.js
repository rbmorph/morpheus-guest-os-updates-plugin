/*
 * Guest OS Updates - "OS Updates" entry in the Morpheus Operations menu.
 *
 * Morpheus has no plugin API for main-menu items, so this script (rendered on every page by the
 * plugin's global UI component, only for users with the Guest OS Updates permission) adds the
 * link itself:
 *   - next to "Reports" in the Operations sub-menu bar, and
 *   - next to "Reports" in the Operations hover menu.
 * The link opens the Operations landing page with #guest-os-updates, and on that page the
 * dashboard is shown in the normal content area (an iframe of /plugin/guest-os-updates/dashboard).
 *
 * Everything is best effort: if Morpheus changes its menu markup, the link simply does not appear
 * and the dashboard stays reachable at /plugin/guest-os-updates/dashboard.
 */
(function () {
	'use strict';
	if (window.__gouNav) return;
	window.__gouNav = true;

	var cfg = window.__gouNavConfig || {};
	var HASH = '#guest-os-updates';
	var LABEL = cfg.label || 'OS Updates';
	var BASE = cfg.basePath || '/plugin/guest-os-updates';
	var MARK = 'data-gou-nav';

	function opsHref() {
		var top = document.querySelector('#app-header a[aria-label="Operations"]');
		var href = top && top.getAttribute('href');
		if (!href || href.charAt(0) !== '/') href = '/operations/dashboard';
		return href.split('#')[0];
	}

	function targetHref() {
		return opsHref() + HASH;
	}

	function active() {
		return window.location.hash === HASH;
	}

	// ---------------------------------------------------------------- icon

	var SVGNS = 'http://www.w3.org/2000/svg';
	// Monitor with a circular "update" arrow, drawn in the same 0..110 box Morpheus uses.
	var ICON_PATHS = [
		'M6,14h98c3.3,0,6,2.7,6,6v58c0,3.3-2.7,6-6,6H62v10h16v6H32v-6h16V84H6c-3.3,0-6-2.7-6-6V20C0,16.7,2.7,14,6,14z M6,20v58h98V20H6z',
		'M55,30c-8.5,0-15.6,5.8-17.5,13.7l-6-1.5C34.1,31.6,43.6,24,55,24c6.4,0,12.2,2.4,16.6,6.4l4.4-4.4V40H62l5.3-5.3C64.1,31.8,59.8,30,55,30z',
		'M55,68c8.5,0,15.6-5.8,17.5-13.7l6,1.5C75.9,66.4,66.4,74,55,74c-6.4,0-12.2-2.4-16.6-6.4L34,72V58h14l-5.3,5.3C45.9,66.2,50.2,68,55,68z'
	];

	function buildIcon(iconClass, selected) {
		var svg = document.createElementNS(SVGNS, 'svg');
		svg.setAttribute('viewBox', '0 0 110 110');
		svg.setAttribute('aria-hidden', 'true');
		if (iconClass) svg.setAttribute('class', iconClass);
		ICON_PATHS.forEach(function (d, i) {
			var p = document.createElementNS(SVGNS, 'path');
			p.setAttribute('d', d);
			p.setAttribute('data-gou-fill', i === 0 ? '1' : '2');
			svg.appendChild(p);
		});
		paintIcon(svg, selected);
		return svg;
	}

	function paintIcon(svg, selected) {
		var paths = svg.querySelectorAll('path[data-gou-fill]');
		for (var i = 0; i < paths.length; i++) {
			var n = paths[i].getAttribute('data-gou-fill');
			paths[i].setAttribute('fill', selected
				? (n === '1' ? 'var(--nav-icon-active-fill-1, currentColor)' : 'var(--nav-icon-active-fill-5, var(--nav-icon-active-fill-1, currentColor))')
				: 'var(--nav-icon-standard-fill, currentColor)');
		}
	}

	// Morpheus icons swap their fills between "active" and "standard" variables when selected.
	function setIconSelected(svg, selected) {
		if (!svg) return;
		if (svg.querySelector('path[data-gou-fill]')) { paintIcon(svg, selected); return; }
		if (selected) return; // never repaint Morpheus' own icons as selected
		var nodes = svg.querySelectorAll('[fill*="--nav-icon-active-fill"]');
		for (var i = 0; i < nodes.length; i++) {
			nodes[i].setAttribute('data-gou-orig-fill', nodes[i].getAttribute('fill'));
			nodes[i].setAttribute('fill', 'var(--nav-icon-standard-fill)');
		}
	}

	function restoreIcon(svg) {
		if (!svg) return;
		var nodes = svg.querySelectorAll('[data-gou-orig-fill]');
		for (var i = 0; i < nodes.length; i++) {
			nodes[i].setAttribute('fill', nodes[i].getAttribute('data-gou-orig-fill'));
			nodes[i].removeAttribute('data-gou-orig-fill');
		}
	}

	// ---------------------------------------------------------------- building the link

	function findClass(el, part) {
		var list = el ? el.classList : [];
		for (var i = 0; i < list.length; i++) {
			if (list[i].indexOf(part) !== -1) return list[i];
		}
		return null;
	}

	function makeLink(reports, selected) {
		var link = reports.cloneNode(true);
		link.setAttribute(MARK, '1');
		link.setAttribute('href', targetHref());
		link.setAttribute('aria-label', LABEL);
		link.removeAttribute('id');
		link.removeAttribute('data-key');
		link.removeAttribute('aria-checked');
		link.setAttribute('target', '_self');

		var inner = link.querySelector('div') || link;
		var oldSvg = inner.querySelector('svg');
		var iconClass = oldSvg ? oldSvg.getAttribute('class') : null;
		var svg = buildIcon(iconClass, selected);
		if (oldSvg) oldSvg.parentNode.replaceChild(svg, oldSvg);
		else inner.insertBefore(svg, inner.firstChild);

		var span = inner.querySelector('span');
		if (span) {
			// Morpheus nests the label (span[data-text] > text); keep the structure, swap the text.
			var deepest = span;
			while (deepest.firstElementChild) deepest = deepest.firstElementChild;
			deepest.textContent = LABEL;
			var withData = inner.querySelectorAll('[data-text]');
			for (var i = 0; i < withData.length; i++) withData[i].setAttribute('data-text', LABEL);
		} else {
			inner.appendChild(document.createTextNode(LABEL));
		}

		var sel = findClass(inner, 'selected-sub-nav-item');
		if (sel) inner.classList.remove(sel);

		link.addEventListener('click', function (e) {
			if (e.button !== 0 || e.metaKey || e.ctrlKey || e.shiftKey || e.altKey) return;
			// Already on the landing page: switch views without reloading.
			if (window.location.pathname === opsHref()) {
				e.preventDefault();
				e.stopPropagation();
				if (!active()) window.location.hash = HASH;
				else show();
			}
		}, true);
		return link;
	}

	// The Operations bar below the header (present while you are in Operations).
	function injectSubNav() {
		var reports = document.querySelector('nav a[href$="/operations/reports"]:not([' + MARK + '])');
		if (!reports || !reports.parentNode) return;
		var existing = reports.parentNode.querySelector('a[' + MARK + ']');
		if (existing) return;
		var link = makeLink(reports, false);
		reports.parentNode.insertBefore(link, reports.nextSibling);
		if (active()) markSelected();
	}

	// The hover / dropdown menu of the Operations header item (rendered in a portal on demand).
	function injectMenus() {
		var items = document.querySelectorAll('[role="menu"] a[href$="/operations/reports"]:not([' + MARK + '])');
		for (var i = 0; i < items.length; i++) {
			var reports = items[i];
			if (reports.parentNode.querySelector('a[' + MARK + ']')) continue;
			var link = makeLink(reports, active());
			link.setAttribute('role', 'menuitem');
			link.removeAttribute('data-selection-mode');
			reports.parentNode.insertBefore(link, reports.nextSibling);
			if (active()) {
				// Morpheus still marks its own page (e.g. Dashboard) as current in this menu.
				var others = reports.parentNode.querySelectorAll('a:not([' + MARK + ']) svg');
				for (var j = 0; j < others.length; j++) setIconSelected(others[j], false);
			}
		}
	}

	// ---------------------------------------------------------------- selection state

	var selectedClass = null;

	function subNavLinks() {
		var ours = document.querySelector('nav a[' + MARK + ']');
		return ours && ours.parentNode ? Array.prototype.slice.call(ours.parentNode.children) : [];
	}

	function markSelected() {
		var links = subNavLinks();
		if (!links.length) return;
		links.forEach(function (a) {
			var inner = a.querySelector('div');
			if (!inner) return;
			var cls = findClass(inner, 'selected-sub-nav-item');
			if (cls) selectedClass = cls;
		});
		if (!selectedClass) {
			// Nothing selected right now: derive the class name from the sub-nav item class.
			var any = links[0] && links[0].querySelector('div');
			var base = any && findClass(any, 'sub-nav-item');
			if (base) selectedClass = base.replace('sub-nav-item', 'selected-sub-nav-item');
		}
		links.forEach(function (a) {
			var inner = a.querySelector('div');
			if (!inner) return;
			var mine = a.hasAttribute(MARK);
			if (selectedClass) inner.classList.toggle(selectedClass, mine);
			if (mine) {
				a.setAttribute('aria-current', 'page');
				setIconSelected(inner.querySelector('svg'), true);
			} else {
				if (a.getAttribute('aria-current') === 'page') {
					a.setAttribute('data-gou-was-current', '1');
					a.removeAttribute('aria-current');
				}
				setIconSelected(inner.querySelector('svg'), false);
			}
		});
	}

	function unmarkSelected() {
		var links = subNavLinks();
		links.forEach(function (a) {
			var inner = a.querySelector('div');
			if (!inner) return;
			if (a.hasAttribute(MARK)) {
				if (selectedClass) inner.classList.remove(selectedClass);
				a.removeAttribute('aria-current');
				setIconSelected(inner.querySelector('svg'), false);
			} else {
				restoreIcon(inner.querySelector('svg'));
				if (a.getAttribute('data-gou-was-current')) {
					a.removeAttribute('data-gou-was-current');
					a.setAttribute('aria-current', 'page');
					if (selectedClass) inner.classList.add(selectedClass);
				}
			}
		});
	}

	// ---------------------------------------------------------------- content area

	var originalTitle = null;

	function mainArea() {
		return document.querySelector('.app-grid .main.container') ||
			document.querySelector('.main.container') ||
			document.querySelector('#main-content') ||
			document.querySelector('main');
	}

	function ensureStyle() {
		if (document.getElementById('gou-nav-style')) return;
		var st = document.createElement('style');
		st.id = 'gou-nav-style';
		if (cfg.nonce) st.setAttribute('nonce', cfg.nonce);
		st.textContent = '.gou-nav-on > :not(.gou-nav-view) { display: none !important; }' +
			'.gou-nav-view { padding-top: 4px; }';
		(document.head || document.documentElement).appendChild(st);
	}

	function show() {
		var main = mainArea();
		if (!main) return false;
		ensureStyle();
		main.classList.add('gou-nav-on');
		var view = main.querySelector(':scope > .gou-nav-view');
		if (!view) {
			view = document.createElement('div');
			view.className = 'gou-nav-view';
			var frame = document.createElement('iframe');
			frame.className = 'gou-frame';
			frame.title = 'Guest OS Updates';
			frame.setAttribute('scrolling', 'no');
			frame.style.cssText = 'display:block;width:100%;height:640px;border:0;background:transparent;';
			frame.src = BASE + '/dashboard?embed=1&mode=dashboard';
			view.appendChild(frame);
			main.appendChild(view);
		}
		if (originalTitle === null) originalTitle = document.title;
		var bar = originalTitle.indexOf('|');
		document.title = LABEL + (bar !== -1 ? ' ' + originalTitle.substring(bar) : '');
		markSelected();
		window.scrollTo(0, 0);
		return true;
	}

	function hide() {
		var main = mainArea();
		if (!main) return;
		var view = main.querySelector(':scope > .gou-nav-view');
		if (!view && !main.classList.contains('gou-nav-on')) return;
		if (view) view.parentNode.removeChild(view);
		main.classList.remove('gou-nav-on');
		if (originalTitle !== null) document.title = originalTitle;
		unmarkSelected();
	}

	function sync() {
		if (active()) show();
		else hide();
	}

	// ---------------------------------------------------------------- startup

	function scan() {
		try {
			injectSubNav();
			injectMenus();
			if (active() && document.querySelector('nav a[' + MARK + ']')) markSelected();
		} catch (e) {
			if (window.console) console.warn('[guest-os-updates] menu link not added', e);
		}
	}

	var pending = false;
	function schedule() {
		if (pending) return;
		pending = true;
		(window.requestAnimationFrame || setTimeout)(function () {
			pending = false;
			scan();
		});
	}

	function start() {
		scan();
		if (active()) {
			// The content area may be rendered after this script runs; retry briefly.
			var tries = 0;
			(function wait() {
				if (show() || ++tries > 50) return;
				setTimeout(wait, 100);
			})();
		}
		if (window.MutationObserver) {
			new MutationObserver(function (records) {
				for (var i = 0; i < records.length; i++) {
					if (records[i].addedNodes && records[i].addedNodes.length) { schedule(); return; }
				}
			}).observe(document.body, { childList: true, subtree: true });
		}
		window.addEventListener('hashchange', sync);
	}

	if (document.readyState === 'loading') document.addEventListener('DOMContentLoaded', start);
	else start();
})();
