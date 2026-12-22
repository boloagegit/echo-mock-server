/**
 * utils.js - Echo Mock Server Shared tool functions
 *
 * Provide global tool functions for use by various components and app.js.
 * Loading sequence: vue.global.prod.js → codemirror → utils.js → components → app.js
 */
const { createApp, ref, computed, watch, onMounted, onUnmounted } = Vue;
const api = async (url, opt = {}) => { const r = await fetch(url, { ...opt, headers: { 'Accept': 'application/json', 'Content-Type': 'application/json', ...(opt.headers || {}) } }); return r };
const fmtTime = (t, short = true) => { if (!t) return ''; return short ? t.substring(5, 16).replace('T', ' ') : t.replace('T', ' ').substring(0, 19) };
const shortId = id => id && id.length > 8 ? id.substring(0, 8) : id;
const daysLeft = (createdAt, extendedAt, retentionDays) => { if (!retentionDays) return null; const baseDate = extendedAt || createdAt; if (!baseDate) return null; const d = Math.ceil((new Date(baseDate).getTime() + retentionDays * 86400000 - Date.now()) / 86400000); return d > 0 ? d : 0; };
const fmtSize = bytes => { if (!bytes) return '0 B'; if (bytes < 1024) return bytes + ' B'; if (bytes < 1024 * 1024) return (bytes / 1024).toFixed(1) + ' KB'; return (bytes / 1024 / 1024).toFixed(2) + ' MB'; };
const reasonText = r => { const map = {match: _t('reasonText.match'), disabled: _t('reasonText.disabled'), condition_not_match: _t('reasonText.condition_not_match'), fallback: _t('reasonText.fallback'), skipped: _t('reasonText.skipped'), 'near-miss': _t('reasonText.nearMiss'), shadowed: _t('reasonText.shadowed'), mismatch: _t('reasonText.mismatch')}; return map[r] || r; };
// Rules using structured conditions (matchSpec) are shown in summary; see match-tree.js.
const hasMatchSpec = r => !!(r && r.matchSpec && typeof r.matchSpec === 'object');
const matchSummary = r => MatchTree.summarizeSpec(r.matchSpec);
const condCount = r => { if (hasMatchSpec(r)) return matchSummary(r).count; const b = (r.bodyCondition||'').split(';').filter(x=>x); const q = (r.queryCondition||'').split(';').filter(x=>x); const h = (r.headerCondition||'').split(';').filter(x=>x); return b.length + q.length + h.length; };
const condTooltip = r => { if (hasMatchSpec(r)) return matchSummary(r).lines.join('\n'); const parts = []; (r.bodyCondition||'').split(';').filter(x=>x).forEach(c => parts.push(c)); (r.queryCondition||'').split(';').filter(x=>x).forEach(c => parts.push('?' + c)); (r.headerCondition||'').split(';').filter(x=>x).forEach(c => parts.push('@' + c)); return parts.join('\n'); };
const condTags = r => { if (hasMatchSpec(r)) { const summary = matchSummary(r); return summary.count ? [{t:'advanced', v:summary.line, label:_t('rules.advancedMatch')}] : []; } const tags = []; (r.bodyCondition||'').split(';').filter(x=>x).forEach(c => { const t = c.trim(); const label = t.startsWith('$.') ? 'JSONPath' : /^\//.test(t) ? 'XPath' : _t('modal.condFieldBody'); tags.push({t:'body',v:c,label}); }); (r.queryCondition||'').split(';').filter(x=>x).forEach(c => tags.push({t:'query',v:c,label:_t('modal.condFieldQuery')})); (r.headerCondition||'').split(';').filter(x=>x).forEach(c => tags.push({t:'header',v:c,label:_t('modal.condFieldHeader')})); return tags; };
const condTagsGrouped = r => { if (hasMatchSpec(r)) { const lines = matchSummary(r).lines; return lines.length ? [{type:'advanced', items: lines.map(line => ({t:'advanced', v:line.trim(), depth:(line.length - line.trimStart().length) / 2, label:_t('rules.advancedMatch')}))}] : []; } const groups = []; const body = (r.bodyCondition||'').split(';').filter(x=>x).map(c => { const t = c.trim(); const label = t.startsWith('$.') ? 'JSONPath' : /^\//.test(t) ? 'XPath' : _t('modal.condFieldBody'); return {t:'body',v:c,label}; }); const query = (r.queryCondition||'').split(';').filter(x=>x).map(c => ({t:'query',v:c,label:_t('modal.condFieldQuery')})); const header = (r.headerCondition||'').split(';').filter(x=>x).map(c => ({t:'header',v:c,label:_t('modal.condFieldHeader')})); if (body.length) { groups.push({type:'body', items:body}); } if (query.length) { groups.push({type:'query', items:query}); } if (header.length) { groups.push({type:'header', items:header}); } return groups; };
const parseTags = t => { try { return t ? JSON.parse(t) : {} } catch { return {} } };
const parseHeaders = t => { try { return t ? JSON.parse(t) : {} } catch { return {} } };
const fmtCond = s => s ? s.split(';').filter(x=>x).join('\n') : '';
// {name} in an HTTP rule path stands for any value (pathTemplate); same names as HttpPathPattern on the server.
const hasPathVariables = path => /\{[\p{L}\p{Nd}_.-]+\}/u.test(path || '');
const fillPathVariables = (path, value) => (path || '').replace(/\{([\p{L}\p{Nd}_.-]+)\}/gu, (_, name) => value ?? name);
/** The path a rule test requests: a sample path the rule matches. */
const ruleTestPath = rule => {
    if (rule.matchKey === '*') { return '/test'; }
    return rule.pathTemplate === false ? rule.matchKey : fillPathVariables(rule.matchKey);
};
const forwardTargetLabel = rule => {
    const mode = rule?.forwardTargetMode || '';
    const protocol = String(rule?.protocol || '').toUpperCase();
    if (mode === 'ORIGINAL_HOST') {
        return rule.forwardOriginalHost ? _t('modal.forwardOriginalHostOverride') : _t('modal.forwardOriginalHost');
    }
    if (mode === 'DEFAULT_CONNECTION') {
        return _t(protocol === 'JMS' ? 'modal.forwardDefaultJmsConnection' : 'modal.forwardDefaultConnection');
    }
    if (mode !== 'CONNECTION') { return mode; }
    const id = protocol === 'JMS'
        ? rule?.jmsTargetConnectionId
        : rule?.httpTargetConnectionId;
    return id == null || id === ''
        ? '-'
        : _t('modal.forwardSpecificConnection', { id });
};
const forwardTargetEndpoint = rule => rule?._forwardTargetEndpoint || '';
const debounce = (fn, delay = 300) => {
    let timer = null;
    const debounced = (...args) => { if (timer) { clearTimeout(timer); } timer = setTimeout(() => { fn(...args); timer = null; }, delay); };
    debounced.cancel = () => { if (timer) { clearTimeout(timer); timer = null; } };
    return debounced;
};

// Dialog accessibility primitives shared by modal components.
const getDialogFocusable = dialog => Array.from(dialog?.querySelectorAll(
    'a[href], button:not([disabled]), input:not([disabled]), select:not([disabled]), textarea:not([disabled]), [tabindex]:not([tabindex="-1"])'
) || []).filter(node => !node.hidden && node.getAttribute('aria-hidden') !== 'true');
const makeOverlaySiblingsInert = overlay => {
    const parent = overlay?.parentElement;
    if (!parent) { return []; }
    const state = Array.from(parent.children).filter(node => node !== overlay).map(node => ({
        node,
        inert: node.inert,
        ariaHidden: node.getAttribute('aria-hidden')
    }));
    state.forEach(({ node }) => {
        node.inert = true;
        node.setAttribute('aria-hidden', 'true');
    });
    return state;
};
const restoreOverlaySiblings = state => {
    (state || []).forEach(({ node, inert, ariaHidden }) => {
        node.inert = inert;
        if (ariaHidden == null) { node.removeAttribute('aria-hidden'); }
        else { node.setAttribute('aria-hidden', ariaHidden); }
    });
};
const trapDialogFocus = (event, dialog) => {
    if (event.key !== 'Tab') { return; }
    const focusable = getDialogFocusable(dialog);
    if (!focusable.length) {
        event.preventDefault();
        dialog?.focus?.();
        return;
    }
    const first = focusable[0];
    const last = focusable[focusable.length - 1];
    if (event.shiftKey && (document.activeElement === first || !dialog?.contains(document.activeElement))) {
        event.preventDefault();
        last.focus();
    } else if (!event.shiftKey && document.activeElement === last) {
        event.preventDefault();
        first.focus();
    }
};
/**
 * Detail drawers keep showing the record already on screen until the next record's
 * data is ready, then swap in a single frame. Without this, stepping through a list
 * blanks the drawer for a frame (content → empty → content), which reads as a flash.
 * Opening from closed waits the same way (up to DETAIL_HOLD_MS), so the drawer slides
 * in already filled instead of filling in mid-slide.
 *
 * `source` runs on the component and returns { open, key, ready, value }; `ready` is
 * true once the current record can be shown (loaded, failed, or nothing to load).
 * Templates read `held.value`, `held.open`, `held.waiting` and `held.stale`.
 */
/** Many conditions, tags or linked rules in a drawer show the first few, then "show all". */
const DETAIL_LIST_PREVIEW = { conditions: 6, links: 8, tags: 8 };
/** Modifier shown in save-shortcut hints (Ctrl+Enter or ⌘+Enter save every form dialog). */
const SAVE_SHORTCUT_KEY = typeof navigator !== 'undefined' && /Mac|iPhone|iPad/.test(navigator.platform || '') ? '⌘' : 'Ctrl';
const DETAIL_HOLD_MS = 300;
const heldDetailMixin = source => ({
    data() { return { heldSnapshot: null, holdExpired: false }; },
    computed: {
        heldSource() { return source.call(this); },
        held() {
            const current = this.heldSource;
            const stale = current.open && !current.ready && !!this.heldSnapshot;
            return {
                value: stale ? this.heldSnapshot : current.value,
                stale,
                waiting: !current.ready && !stale,
                open: current.open && (current.ready || stale || this.holdExpired),
            };
        },
    },
    watch: {
        heldSource: {
            immediate: true,
            handler(current, previous) {
                if (!current.open || current.ready) {
                    clearTimeout(this.holdTimer);
                    this.heldSnapshot = current.open ? current.value : null;
                    this.holdExpired = false;
                } else if (!previous || !previous.open || previous.key !== current.key) {
                    clearTimeout(this.holdTimer);
                    this.holdExpired = false;
                    this.holdTimer = setTimeout(() => { this.holdExpired = true; }, DETAIL_HOLD_MS);
                }
            },
        },
    },
    beforeUnmount() { clearTimeout(this.holdTimer); },
});

const deserializeSseEvents = (jsonStr) => {
    const defaultEvent = () => ({ event: '', data: '', id: '', delayMs: 0, type: 'normal' });
    if (jsonStr == null || typeof jsonStr !== 'string' || !jsonStr.trim()) { return [defaultEvent()]; }
    try {
        const arr = JSON.parse(jsonStr);
        if (!Array.isArray(arr)) { return [defaultEvent()]; }
        return arr.map(e => ({
            event: (e.event != null ? String(e.event) : ''),
            data: (e.data != null ? String(e.data) : ''),
            id: (e.id != null ? String(e.id) : ''),
            delayMs: (typeof e.delayMs === 'number' ? e.delayMs : 0),
            type: (e.type === 'error' || e.type === 'abort') ? e.type : 'normal'
        }));
    } catch (ex) { return [defaultEvent()]; }
};
const serializeSseEvents = (events) => {
    const arr = events.map(e => {
        const obj = {};
        obj.event = (e.event && e.event.trim()) ? e.event : null;
        obj.data = e.data != null ? String(e.data) : '';
        obj.id = (e.id && e.id.trim()) ? e.id : null;
        obj.delayMs = typeof e.delayMs === 'number' ? e.delayMs : 0;
        if (e.type && e.type !== 'normal') { obj.type = e.type; }
        return obj;
    });
    return JSON.stringify(arr, null, 2);
};

// Incremental SSE framing. UTF-8 decoding belongs to the streaming TextDecoder.
const createSseParser = onEvent => {
    let line = '', skipLf = false, data = [], event = '', lastId = '';
    const consumeLine = () => {
        if (line === '') {
            if (data.length) onEvent({ event, data: data.join('\n'), id: lastId });
            data = [];
            event = '';
        } else if (!line.startsWith(':')) {
            const colon = line.indexOf(':');
            const field = colon < 0 ? line : line.slice(0, colon);
            let value = colon < 0 ? '' : line.slice(colon + 1);
            if (value.startsWith(' ')) value = value.slice(1);
            if (field === 'data') data.push(value);
            else if (field === 'event') event = value;
            else if (field === 'id' && !value.includes('\0')) lastId = value;
        }
        line = '';
    };
    return {
        push(text) {
            for (const char of text) {
                if (skipLf) {
                    skipLf = false;
                    if (char === '\n') continue;
                }
                if (char === '\r' || char === '\n') {
                    consumeLine();
                    skipLf = char === '\r';
                } else line += char;
            }
        },
        // EOF does not dispatch an event without its terminating blank line.
        finish() { line = ''; data = []; event = ''; }
    };
};
/**
 * When the write action (enable, delete, extend...) of the same item is still being processed, repeated triggers, such as double-clicking, are ignored.
 * The confirmation dialog box is also counted as being processed, so repeated clicks will not overlap the second action. key is composed of action plus item ID.
 */
const createInFlight = () => {
    const pending = new Set();
    const run = async (key, task) => {
        if (pending.has(key)) { return undefined; }
        pending.add(key);
        try { return await task(); } finally { pending.delete(key); }
    };
    return { run, isPending: key => pending.has(key) };
};
let _showToast = null;
let _t = null;
/** Message for a 413 from an import endpoint; the body names the limit when Echo, not a proxy, refused it. */
const importTooLargeMessage = (d, translate = _t) => {
    const max = Number(d && d.maxBytes);
    if (!(max > 0)) { return translate('modal.importFileTooLargeUnknown'); }
    const mb = Math.round(max / 1048576 * 10) / 10;
    return translate('modal.importFileTooLarge', { max: mb >= 1 ? `${mb} MB` : `${Math.round(max / 1024)} KB` });
};

const apiCall = async (url, opt = {}, config = {}) => {
    // quietStatuses: The status code is handled by the caller itself and no general error is displayed.
    const { silent = false, errorMsg = '', quietStatuses = [] } = config;
    try {
        const headers = { 'Accept': 'application/json', ...(opt.headers || {}) };
        const isFormData = typeof FormData !== 'undefined' && opt.body instanceof FormData;
        if (!isFormData && opt.body != null && !headers['Content-Type']) {
            headers['Content-Type'] = 'application/json';
        }
        const r = await fetch(url, { ...opt, headers });
        if (quietStatuses.includes(r.status)) { return r; }
        if (r.status === 401 || r.status === 403) {
            // 403 means signed in without the required role, so asking to log in again would mislead.
            if (!silent) { _showToast(_t(r.status === 403 ? 'toast.permissionDenied' : 'toast.loginRequired'), 'error'); }
            return r;
        }
        if (r.status === 409) {
            if (!silent) { _showToast(_t('toast.dataConflict'), 'error'); }
            return r;
        }
        if (!r.ok && !silent) {
            try { const body = await r.clone().json(); _showToast(body.error || errorMsg || _t('toast.operationFailed'), 'error'); }
            catch { _showToast(errorMsg || _t('toast.operationFailed'), 'error'); }
        }
        return r;
    } catch (e) {
        if (e && e.name === 'AbortError') { return null; }
        if (!silent) { _showToast(_t('toast.networkError'), 'error'); }
        console.warn('API call failed:', url, e);
        return null;
    }
};
