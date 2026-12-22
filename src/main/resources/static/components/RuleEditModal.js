/**
 * RuleEditModal - Rule creation/editing Modal
 * The largest component, including protocol switching, condition matching, response editing, SSE editor, test area and other functions.
 * The response content uses the shared ui-code-viewer (the same toolbar as the drawer), synchronized with the parent layer with props/event.
 */
const RuleEditModal = {
    props: {
        show: Boolean,
        editing: Object,
        editorMode: { type: String, default: 'form' },
        form: Object,
        conditions: Array,
        // Advanced conditions (matchSpec): see match-tree.js and MatchTreeEditor.js
        matchMode: { type: String, default: 'simple' },
        matchTree: Object,
        matchError: String,
        matchSwitchPending: Boolean,
        matchSources: { type: Array, default: () => ['body', 'query', 'header'] },
        formErrors: Object,
        canSave: Boolean,
        saving: Boolean,
        maximized: Boolean,
        showCatchAllWarning: Boolean,
        catchAllConfirmed: Boolean,
        showBodyConditionWarning: Boolean,
        jmsEnabled: Boolean,
        scenarioEnabled: Boolean,
        httpLabel: String,
        jmsLabel: String,
        httpTargetConnections: Array,
        jmsTargetConnections: Array,
        responseSummary: Array,
        filteredResponsePicker: Array,
        responsePickerSearch: String,
        responseDropdownOpen: Boolean,
        responsePickerSseOnly: Boolean,
        responsePickerPage: Number,
        responsePickerTotalElements: Number,
        responsePickerTotalPages: Number,
        responsePickerLoading: Boolean,
        responsePickerError: Boolean,
        sseEvents: Array,
        testExpanded: Boolean,
        testParams: Object,
        testResult: Object,
        testLoading: Boolean,
        testSseEvents: Array,
        testSseMode: Boolean,
        previewResponseBody: String,
        previewResponseLoading: Boolean,
        previewResponseLoadFailed: Boolean,
        previewEditing: Boolean,
        previewEditBody: String,
        previewResponseUsageCount: Number,
        previewSaving: Boolean,
        newTag: Object,
        newHeader: Object,
    },
    emits: [
        'close', 'save', 'update:maximized', 'update:catch-all-confirmed',
        'set-protocol', 'on-response-mode-change',
        'add-condition', 'remove-condition',
        'set-match-mode', 'confirm-match-simple', 'cancel-match-simple',
        'add-tag', 'remove-tag', 'add-header', 'remove-header',
        'update:test-expanded', 'run-test', 'stop-sse-test', 'generate-test-data',
        'add-sse-event', 'remove-sse-event',
        'update:response-picker-search', 'update:response-dropdown-open',
        'update:response-picker-sse-only',
        'open-response-picker', 'search-response-picker',
        'change-response-picker-page', 'select-response',
        'toggle-preview-editing', 'save-preview-response',
        'update:preview-edit-body', 'copy-text',
        'go-to-responses',
        'clear-response-selection',
        'reorder-sse-events',
        'apply-template',
        'change-editor-mode',
    ],
    inject: ['t'],
    setup(props, { emit }) {
        const { ref } = Vue;
        const t = Vue.inject('t');
        const dialogRef = ref(null);
        const sseEditor = ref(null);
        const responsePickerLaunch = ref(null);
        const responsePickerInput = ref(null);
        const responsePickerActiveIndex = ref(-1);
        // The response content can take over the whole editor body for long bodies; Esc returns.
        const contentExpanded = ref(false);
        // Condition number: Easy mode is the condition column, advanced mode is the condition in the tree (leaf nodes and legacy fragments)
        const conditionTotal = Vue.computed(() => (props.matchMode === 'advanced' && props.matchTree
            ? MatchTree.count(props.matchTree) : props.conditions.length));
        const hasLegacyConditions = Vue.computed(() => props.matchMode === 'advanced' && props.matchTree
            && MatchTree.hasLegacy(props.matchTree));
        // The expected value is equal to the condition starting with = (mostly written as ==). The extra = during comparison will become part of the expected value.
        const doubleEqualsConditions = Vue.computed(() => (props.matchMode === 'advanced'
            ? (props.matchTree ? MatchTree.doubleEqualsConditions(props.matchTree) : [])
            : props.conditions.filter(c => c.field && MatchTree.hasDoubleEquals(c.field + (c.operator || '=') + (c.value || ''), c.type))
                .map(c => c.field + (c.operator || '=') + c.value)));
        // There are only old format fragments, but the conditional column cannot be fully expressed (for example, there are no operators), so it is displayed in advanced mode.
        const legacyNotSimple = Vue.computed(() => {
            if (!hasLegacyConditions.value) return false;
            const strings = MatchTree.toLegacyStrings(props.matchTree);
            return !!strings && !MatchTree.toSimpleRows(strings.bodyCondition, strings.queryCondition, strings.headerCondition);
        });
        const matchModeOptions = Vue.computed(() => [
            { value: 'simple', label: t('match.modeSimple') },
            { value: 'advanced', label: t('match.modeAdvanced') },
        ]);
        const templateMenuItems = Vue.computed(() => [
            { key: 'json', label: 'JSON', icon: 'bi-braces' },
            { key: 'xml', label: 'XML', icon: 'bi-code-slash' },
            { key: 'text', label: t('modal.plainText'), icon: 'bi-file-text' },
        ]);
        // The viewer shows once a selected response has loaded and has a body (or is being edited).
        const showPreviewViewer = Vue.computed(() => !!props.form?.responseId && !props.previewResponseLoading && !props.previewResponseLoadFailed
            && (!!props.previewResponseBody?.length || props.previewEditing));
        const editResponseLabel = Vue.computed(() => (selectedResponse.value?.usageCount || props.previewResponseUsageCount) > 1 ? t('modal.editSharedResponse') : t('modal.editResponse2'));
        const responsePickerResults = ref(null);
        // A new page (or search) starts at its first row.
        Vue.watch(() => props.filteredResponsePicker, () => Vue.nextTick(() => { if (responsePickerResults.value) responsePickerResults.value.scrollTop = 0; }));
        let previousFocus = null;
        let lastOutsideInteraction = null;

        const rememberOutsideInteraction = event => {
            if (props.show || !(event.target instanceof HTMLElement)) return;
            lastOutsideInteraction = event.target.closest('button, a[href], input, select, textarea, [tabindex]');
        };

        const focusableElements = () => {
            if (!dialogRef.value) return [];
            return [...dialogRef.value.querySelectorAll(
                'button:not([disabled]), input:not([disabled]), select:not([disabled]), textarea:not([disabled]), [contenteditable="true"], [tabindex]:not([tabindex="-1"])'
            )].filter(element => element.offsetParent !== null && !element.closest('[inert]'));
        };
        const closeResponsePicker = () => {
            responsePickerActiveIndex.value = -1;
            emit('update:response-dropdown-open', false);
            Vue.nextTick(() => responsePickerLaunch.value?.focus());
        };
        const responseOptionId = response => response ? `rule-response-option-${String(response.id).replace(/[^a-zA-Z0-9_-]/g, '-')}` : undefined;
        const scrollActiveResponseIntoView = () => Vue.nextTick(() => {
            const response = props.filteredResponsePicker[responsePickerActiveIndex.value];
            if (response) document.getElementById(responseOptionId(response))?.scrollIntoView({ block: 'nearest' });
        });
        const openResponsePicker = () => {
            responsePickerActiveIndex.value = -1;
            // The picker covers the pane from its top; start there so it is never half off screen.
            dialogRef.value?.querySelector('.rule-right')?.scrollTo({ top: 0 });
            emit('open-response-picker');
        };
        const toggleResponsePicker = () => {
            if (props.responseDropdownOpen) closeResponsePicker();
            else {
                openResponsePicker();
                Vue.nextTick(() => responsePickerInput.value?.focus());
            }
        };
        const selectResponse = response => {
            if (!response) return;
            emit('select-response', response);
            closeResponsePicker();
        };
        const moveResponsePicker = direction => {
            const count = props.filteredResponsePicker.length;
            if (!count) return;
            if (!props.responseDropdownOpen) {
                emit('update:response-dropdown-open', true);
                responsePickerActiveIndex.value = direction > 0 ? 0 : count - 1;
                scrollActiveResponseIntoView();
                return;
            }
            const current = responsePickerActiveIndex.value < 0 ? 0 : responsePickerActiveIndex.value;
            responsePickerActiveIndex.value = (current + direction + count) % count;
            scrollActiveResponseIntoView();
        };
        const onResponsePickerKeydown = event => {
            if (event.key === 'ArrowDown' || event.key === 'ArrowUp') {
                event.preventDefault();
                moveResponsePicker(event.key === 'ArrowDown' ? 1 : -1);
            } else if (event.key === 'Home' && props.responseDropdownOpen) {
                event.preventDefault();
                responsePickerActiveIndex.value = props.filteredResponsePicker.length ? 0 : -1;
                scrollActiveResponseIntoView();
            } else if (event.key === 'End' && props.responseDropdownOpen) {
                event.preventDefault();
                responsePickerActiveIndex.value = props.filteredResponsePicker.length - 1;
                scrollActiveResponseIntoView();
            } else if (event.key === 'Enter' && props.responseDropdownOpen && responsePickerActiveIndex.value >= 0) {
                event.preventDefault();
                selectResponse(props.filteredResponsePicker[responsePickerActiveIndex.value]);
            } else if (event.key === 'Enter' && props.responseDropdownOpen) {
                event.preventDefault();
                emit('search-response-picker');
            } else if (event.key === 'Escape' && props.responseDropdownOpen) {
                event.preventDefault();
                event.stopPropagation();
                closeResponsePicker();
            }
        };
        const onResponseSearchInput = event => {
            emit('update:response-picker-search', event.target.value);
            responsePickerActiveIndex.value = -1;
        };
        const clearResponseSearch = () => {
            emit('update:response-picker-search', '');
            responsePickerActiveIndex.value = -1;
            Vue.nextTick(() => {
                responsePickerInput.value?.focus();
                emit('search-response-picker');
            });
        };
        const saveShortcutKey = SAVE_SHORTCUT_KEY;
        // Keep Save enabled while bulk paste is open: the pasted data may fix currently invalid events, such as a new rule's empty events.
        const sseBulkPending = Vue.computed(() => !!sseEditor.value?.bulkPending);
        /** Save action: apply pending SSE bulk paste first, stop on invalid input, and wait for events and save eligibility to update before saving. */
        const requestSave = async close => {
            if (sseEditor.value && !sseEditor.value.commitPending()) return;
            await Vue.nextTick();
            if (props.canSave && !props.saving) emit('save', close);
        };
        const onDialogKeydown = event => {
            if (event.key === 'Enter' && (event.ctrlKey || event.metaKey) && props.editorMode === 'form') {
                event.preventDefault();
                if (props.canSave && !props.saving) emit('save', true);
                return;
            }
            if (event.key === 'Escape') {
                event.preventDefault();
                event.stopPropagation();
                if (props.responseDropdownOpen) closeResponsePicker();
                else if (contentExpanded.value) contentExpanded.value = false;
                else emit('close');
                return;
            }
            if (event.key !== 'Tab') return;
            const focusable = focusableElements();
            if (!focusable.length) {
                event.preventDefault();
                dialogRef.value?.focus();
                return;
            }
            const first = focusable[0];
            const last = focusable[focusable.length - 1];
            if (event.shiftKey && (document.activeElement === first || document.activeElement === dialogRef.value || !dialogRef.value?.contains(document.activeElement))) {
                event.preventDefault();
                last.focus();
            } else if (!event.shiftKey && document.activeElement === last) {
                event.preventDefault();
                first.focus();
            }
        };
        // Selected response computed (to avoid duplication of find in template)
        const selectedResponse = Vue.computed(() =>
            props.responseSummary.find(r => r.id === props.form.responseId)
        );
        const forwardSelection = Vue.computed({
            get: () => props.form.forwardTargetMode === 'CONNECTION'
                ? 'CONNECTION:' + (props.form.protocol === 'JMS'
                    ? (props.form.jmsTargetConnectionId || '')
                    : (props.form.httpTargetConnectionId || ''))
                : (props.form.forwardTargetMode
                    || (props.form.protocol === 'JMS' ? 'DEFAULT_CONNECTION' : 'ORIGINAL_HOST')),
            set: value => {
                if (value.startsWith('CONNECTION:')) {
                    props.form.forwardTargetMode = 'CONNECTION';
                    const id = value.substring('CONNECTION:'.length);
                    if (props.form.protocol === 'JMS') {
                        props.form.jmsTargetConnectionId = id;
                        props.form.httpTargetConnectionId = null;
                    } else {
                        props.form.httpTargetConnectionId = Number(id);
                        props.form.jmsTargetConnectionId = null;
                    }
                } else {
                    props.form.forwardTargetMode = value;
                    props.form.httpTargetConnectionId = null;
                    props.form.jmsTargetConnectionId = null;
                }
            }
        });
        const availableHttpTargetConnections = Vue.computed(() =>
            (props.httpTargetConnections || []).filter(target =>
                target.enabled || target.id === props.form.httpTargetConnectionId
            )
        );
        const defaultHttpTargetConnection = Vue.computed(() =>
            (props.httpTargetConnections || []).find(target => target.defaultConnection && target.enabled)
        );
        const availableJmsTargetConnections = Vue.computed(() =>
            (props.jmsTargetConnections || []).filter(target =>
                !target.legacy && (target.enabled || target.id === props.form.jmsTargetConnectionId)
            )
        );
        const defaultJmsTargetConnection = Vue.computed(() => {
            const targets = props.jmsTargetConnections || [];
            return targets.find(target => target.legacy && target.enabled)
                || targets.find(target => !target.legacy && target.defaultConnection && target.enabled);
        });
        const targetDisplayName = target => target?.legacy
            ? (target.name || t('settings.jmsApplicationTarget')) : (target?.name || '—');
        const ruleMode = Vue.computed({
            get: () => {
                if (props.form.faultType && props.form.faultType !== 'NONE') return 'FAULT';
                return props.form.action === 'FORWARD' ? 'FORWARD' : 'MOCK';
            },
            set: mode => {
                if (mode === 'FORWARD') {
                    props.form.action = 'FORWARD';
                    props.form.faultType = 'NONE';
                    props.form.sseEnabled = false;
                    return;
                }
                props.form.action = 'MOCK';
                if (mode === 'FAULT') {
                    if (!props.form.faultType || props.form.faultType === 'NONE') {
                        props.form.faultType = 'CONNECTION_RESET';
                    }
                    props.form.sseEnabled = false;
                    return;
                }
                props.form.faultType = 'NONE';
            }
        });
        const ruleModeOptions = Vue.computed(() => [
            { value: 'MOCK', label: t('modal.mockResponseAction'), icon: 'bi-reply' },
            { value: 'FORWARD', label: t('modal.forwardAction'), icon: 'bi-arrow-right' },
            { value: 'FAULT', label: t('modal.faultAction'), icon: 'bi-exclamation-triangle' },
        ]);
        const editorModeTabs = Vue.computed(() => [
            { value: 'form', label: t('modal.formSettingMode'), icon: 'bi-ui-checks-grid' },
            { value: 'declarative', label: t('modal.declarativeSettingMode'), icon: 'bi-braces' },
        ]);
        const protocolOptions = Vue.computed(() => [
            { value: 'HTTP', label: props.httpLabel, icon: 'bi-globe' },
            { value: 'JMS', label: props.jmsLabel, icon: 'bi-envelope', disabled: !props.jmsEnabled },
        ]);
        const responseModeOptions = Vue.computed(() => [
            { value: 'new', label: t('modal.createNewResponse'), icon: 'bi-file-earmark-plus' },
            { value: 'existing', label: t('modal.useExisting'), icon: 'bi-collection' },
        ]);
        const methodOptions = ['GET', 'POST', 'PUT', 'DELETE', 'PATCH'].map(method => ({ value: method, label: method, class: method }));
        const responsePickerFilterOptions = Vue.computed(() => [
            { value: false, label: t('modal.all') },
            { value: true, label: 'SSE' },
        ]);
        const setResponseMode = mode => {
            props.form.responseMode = mode;
            emit('on-response-mode-change');
        };
        const faultEnabled = Vue.computed(() =>
            Boolean(props.form.faultType && props.form.faultType !== 'NONE')
        );
        const faultBehaviorHint = Vue.computed(() => {
            const suffix = props.form.protocol === 'JMS' ? 'Jms' : 'Http';
            return props.form.faultType === 'EMPTY_RESPONSE'
                ? t('modal.faultEmptyResponse' + suffix + 'Hint')
                : t('modal.faultConnectionReset' + suffix + 'Hint');
        });
        const ruleModeDescription = Vue.computed(() => {
            if (ruleMode.value === 'FAULT') return faultBehaviorHint.value;
            if (ruleMode.value === 'FORWARD') {
                return props.form.protocol === 'JMS'
                    ? t('modal.ruleResultForwardJmsHint')
                    : t('modal.ruleResultForwardHint');
            }
            return t('modal.ruleResultMockHint');
        });
        const responseTypeOptions = Vue.computed(() => [
            { value: false, label: t('modal.responseTypeGeneral') },
            { value: true, label: t('modal.responseTypeSseStream') },
        ]);
        /** The header's one-line summary: request → what happens. */
        const ruleModeSummary = Vue.computed(() => {
            if (ruleMode.value === 'FAULT') return t('modal.faultAction');
            if (ruleMode.value === 'FORWARD') return t('modal.forwardAction') + ' · ' + forwardTargetLabel.value;
            const parts = [];
            if (props.form.protocol === 'HTTP' && props.form.status) parts.push(String(props.form.status));
            if (props.form.responseMode === 'existing') {
                if (props.form.responseId) parts.push(selectedResponse.value?.description || '#' + props.form.responseId);
            } else {
                parts.push(props.form.responseDescription || t('modal.createNewResponse'));
            }
            return parts.join(' · ');
        });
        const ruleSettingsSummary = Vue.computed(() => {
            const parts = [t('modal.priority') + ' ' + (props.form.priority || 0)];
            const tagCount = Object.keys(parseTags(props.form.tags)).length;
            if (tagCount) parts.push(t('rules.tagCountSummary', { count: tagCount }));
            if (props.form.scenarioName) parts.push(props.form.scenarioName);
            return parts.join(' · ');
        });
        const faultConnectionResetLabel = Vue.computed(() =>
            props.form.protocol === 'JMS'
                ? t('modal.faultSkipJmsReply')
                : t('modal.faultConnectionReset')
        );
        const mockAdvancedOpen = ref(false);
        const forwardAdvancedOpen = ref(false);
        const faultAdvancedOpen = ref(false);
        const responseHeaderCount = Vue.computed(() =>
            props.form.protocol === 'HTTP' ? Object.keys(parseHeaders(props.form.responseHeaders)).length : 0
        );
        const hasAdvancedTiming = () => Number(props.form.delayMs || 0) > 0 || Number(props.form.maxDelayMs || 0) > 0;
        const delaySummary = Vue.computed(() => {
            const minimum = Number(props.form.delayMs || 0);
            const maximum = Number(props.form.maxDelayMs || 0);
            if (maximum > minimum) return t('modal.delayRangeSummary', { min: minimum, max: maximum });
            if (minimum > 0) return t('modal.delayValueSummary', { value: minimum });
            return t('modal.noDelay');
        });
        const mockAdvancedSummary = Vue.computed(() => {
            if (!hasAdvancedTiming() && responseHeaderCount.value === 0) {
                return props.form.protocol === 'HTTP' ? t('modal.advancedMockHint') : t('modal.advancedJmsHint');
            }
            const parts = [];
            if (hasAdvancedTiming()) parts.push(delaySummary.value);
            if (responseHeaderCount.value > 0) {
                parts.push(t('modal.headerCountSummary', { count: responseHeaderCount.value }));
            }
            return parts.join(' · ');
        });
        const forwardOverridesCount = Vue.computed(() => {
            const ov = props.form.forwardOverrides;
            if (!ov || typeof ov !== 'object') return 0;
            let count = 0;
            if (ov.path) count += 1;
            if (ov.setHeaders) count += Object.keys(ov.setHeaders).length;
            if (Array.isArray(ov.removeHeaders)) count += ov.removeHeaders.length;
            if (ov.setQuery) count += Object.keys(ov.setQuery).length;
            if (Array.isArray(ov.removeQuery)) count += ov.removeQuery.length;
            return count;
        });
        const updateForwardOverrides = mutator => {
            const next = props.form.forwardOverrides && typeof props.form.forwardOverrides === 'object'
                ? JSON.parse(JSON.stringify(props.form.forwardOverrides)) : {};
            mutator(next);
            if (!next.path) delete next.path;
            if (!next.setHeaders || Object.keys(next.setHeaders).length === 0) delete next.setHeaders;
            if (!Array.isArray(next.removeHeaders) || next.removeHeaders.length === 0) delete next.removeHeaders;
            if (!next.setQuery || Object.keys(next.setQuery).length === 0) delete next.setQuery;
            if (!Array.isArray(next.removeQuery) || next.removeQuery.length === 0) delete next.removeQuery;
            props.form.forwardOverrides = Object.keys(next).length > 0 ? next : null;
        };
        const forwardOverridePath = Vue.computed({
            get: () => props.form.forwardOverrides?.path || '',
            set: val => updateForwardOverrides(ov => { ov.path = (val || '').trim(); })
        });
        const forwardSetHeaderRows = ref([]);
        const forwardSetQueryRows = ref([]);
        const loadForwardOverrideRows = () => {
            const ov = props.form.forwardOverrides;
            forwardSetHeaderRows.value = ov?.setHeaders
                ? Object.entries(ov.setHeaders).map(([key, value]) => ({ key, value: String(value ?? '') }))
                : [];
            forwardSetQueryRows.value = ov?.setQuery
                ? Object.entries(ov.setQuery).map(([key, value]) => ({ key, value: String(value ?? '') }))
                : [];
        };
        const syncForwardSetHeaders = () => {
            updateForwardOverrides(ov => {
                const map = {};
                for (const row of forwardSetHeaderRows.value) {
                    const k = (row.key || '').trim();
                    if (k) map[k] = row.value ?? '';
                }
                ov.setHeaders = map;
            });
        };
        const addForwardSetHeader = () => {
            forwardSetHeaderRows.value.push({ key: '', value: '' });
        };
        const removeForwardSetHeader = index => {
            forwardSetHeaderRows.value.splice(index, 1);
            syncForwardSetHeaders();
        };
        const forwardRemoveHeadersText = Vue.computed({
            get: () => (props.form.forwardOverrides?.removeHeaders || []).join(', '),
            set: val => updateForwardOverrides(ov => {
                ov.removeHeaders = (val || '').split(',').map(s => s.trim()).filter(Boolean);
            })
        });
        const syncForwardSetQuery = () => {
            updateForwardOverrides(ov => {
                const map = {};
                for (const row of forwardSetQueryRows.value) {
                    const k = (row.key || '').trim();
                    if (k) map[k] = row.value ?? '';
                }
                ov.setQuery = map;
            });
        };
        const addForwardSetQuery = () => {
            forwardSetQueryRows.value.push({ key: '', value: '' });
        };
        const removeForwardSetQuery = index => {
            forwardSetQueryRows.value.splice(index, 1);
            syncForwardSetQuery();
        };
        const forwardRemoveQueryText = Vue.computed({
            get: () => (props.form.forwardOverrides?.removeQuery || []).join(', '),
            set: val => updateForwardOverrides(ov => {
                ov.removeQuery = (val || '').split(',').map(s => s.trim()).filter(Boolean);
            })
        });
        const forwardAdvancedSummary = Vue.computed(() => {
            const parts = [];
            if (hasAdvancedTiming()) parts.push(delaySummary.value);
            if (props.form.protocol === 'HTTP' && forwardOverridesCount.value > 0) {
                parts.push(t('modal.forwardOverridesSummary', { count: forwardOverridesCount.value }));
            }
            return parts.length > 0 ? parts.join(' · ') : t('modal.advancedForwardHint');
        });
        const faultAdvancedSummary = Vue.computed(() =>
            hasAdvancedTiming() ? delaySummary.value : t('modal.advancedFaultHint')
        );
        const syncAdvancedDisclosure = () => {
            const timingConfigured = hasAdvancedTiming();
            mockAdvancedOpen.value = timingConfigured || responseHeaderCount.value > 0;
            forwardAdvancedOpen.value = timingConfigured || forwardOverridesCount.value > 0;
            faultAdvancedOpen.value = timingConfigured;
            loadForwardOverrideRows();
        };
        const setMockAdvancedOpen = event => { mockAdvancedOpen.value = event.currentTarget.open; };
        const setForwardAdvancedOpen = event => { forwardAdvancedOpen.value = event.currentTarget.open; };
        const setFaultAdvancedOpen = event => { faultAdvancedOpen.value = event.currentTarget.open; };
        const selectedForwardTarget = Vue.computed(() => {
            const mode = props.form.forwardTargetMode
                || (props.form.protocol === 'JMS' ? 'DEFAULT_CONNECTION' : 'ORIGINAL_HOST');
            if (mode === 'CONNECTION') {
                return props.form.protocol === 'JMS'
                    ? (props.jmsTargetConnections || []).find(target => target.id === props.form.jmsTargetConnectionId)
                    : (props.httpTargetConnections || []).find(target => target.id === props.form.httpTargetConnectionId);
            }
            if (mode === 'DEFAULT_CONNECTION') {
                return props.form.protocol === 'JMS'
                    ? defaultJmsTargetConnection.value : defaultHttpTargetConnection.value;
            }
            return null;
        });
        const pathHasVariables = Vue.computed(() => hasPathVariables(props.form.matchKey));
        const togglePathTemplate = () => { props.form.pathTemplate = props.form.pathTemplate === false; };
        const pathTemplateHint = Vue.computed(() => props.form.pathTemplate === false
            ? t('modal.pathTemplateOffHint')
            : t('modal.pathTemplateOnHint', { path: fillPathVariables(props.form.matchKey, '123') }));
        const forwardSourceSummary = Vue.computed(() => {
            if (props.form.protocol === 'JMS') return props.form.matchKey || '*';
            const method = props.form.method || 'GET';
            const path = !props.form.matchKey || props.form.matchKey === '*' ? '/…' : props.form.matchKey;
            return `${method} ${path}`;
        });
        const forwardTargetLabel = Vue.computed(() => {
            const mode = props.form.forwardTargetMode
                || (props.form.protocol === 'JMS' ? 'DEFAULT_CONNECTION' : 'ORIGINAL_HOST');
            if (mode === 'ORIGINAL_HOST') {
                return props.form.forwardOriginalHost || 'X-Original-Host';
            }
            if (selectedForwardTarget.value) return targetDisplayName(selectedForwardTarget.value);
            return mode === 'DEFAULT_CONNECTION' ? t('modal.forwardDefaultMissing') : '—';
        });
        const forwardDestinationUrl = Vue.computed(() => {
            if (props.form.protocol === 'JMS') {
                const target = selectedForwardTarget.value;
                return target ? `${target.serverUrl} · ${target.queueName}` : '—';
            }
            const overridePath = props.form.forwardOverrides?.path;
            const path = overridePath || (!props.form.matchKey || props.form.matchKey === '*' ? '/…' : props.form.matchKey);
            if ((props.form.forwardTargetMode || 'ORIGINAL_HOST') === 'ORIGINAL_HOST') {
                const host = props.form.forwardOriginalHost;
                return (host ? 'https://' + host : 'X-Original-Host') + path;
            }
            const target = selectedForwardTarget.value;
            if (!target) return '—';
            return target.baseUrl.replace(/\/+$/, '') + (path.startsWith('/') ? path : '/' + path);
        });
        // Splitter drag logic (local to component)
        const savedSplitRatio = parseFloat(localStorage.getItem('echo_modal_split_ratio'));
        const splitRatio = ref(savedSplitRatio > 0 && savedSplitRatio < 1 ? savedSplitRatio : 0.42);
        const splitterDragging = ref(false);
        const applySplitRatio = () => {
            const editor = document.querySelector('.rule-editor');
            if (!editor) { return; }
            const left = editor.querySelector('.rule-left');
            if (!left) { return; }
            const w = editor.clientWidth - 6;
            left.style.width = Math.round(w * splitRatio.value) + 'px';
        };
        const resizeSplitterBy = delta => {
            splitRatio.value = Math.max(0.15, Math.min(0.65, splitRatio.value + delta));
            applySplitRatio();
            localStorage.setItem('echo_modal_split_ratio', splitRatio.value.toFixed(4));
        };
        const startSplitterDrag = (e) => {
            e.preventDefault();
            splitterDragging.value = true;
            document.body.classList.add('splitter-dragging');
            const editor = document.querySelector('.rule-editor');
            if (!editor) { return; }
            const rect = editor.getBoundingClientRect();
            const totalW = rect.width - 6;
            const onMove = (ev) => {
                const x = ev.clientX - rect.left - 3;
                const ratio = Math.max(0.15, Math.min(0.65, x / totalW));
                splitRatio.value = ratio;
                const left = editor.querySelector('.rule-left');
                if (left) { left.style.width = Math.round(totalW * ratio) + 'px'; }
            };
            const onUp = () => {
                splitterDragging.value = false;
                document.body.classList.remove('splitter-dragging');
                localStorage.setItem('echo_modal_split_ratio', splitRatio.value.toFixed(4));
                document.removeEventListener('mousemove', onMove);
                document.removeEventListener('mouseup', onUp);
            };
            document.addEventListener('mousemove', onMove);
            document.addEventListener('mouseup', onUp);
        };
        // Apply split ratio when modal opens
        Vue.watch(() => props.show, (v) => {
            if (v) {
                syncAdvancedDisclosure();
                previousFocus = document.activeElement instanceof HTMLElement && document.activeElement !== document.body
                    ? document.activeElement
                    : lastOutsideInteraction;
                Vue.nextTick(() => {
                    applySplitRatio();
                    dialogRef.value?.focus();
                });
            } else if (previousFocus instanceof HTMLElement && document.contains(previousFocus)) {
                const focusTarget = previousFocus;
                Vue.nextTick(() => focusTarget.focus());
                previousFocus = null;
            }
        });
        // The form pane is recreated after leaving the declarative editor.
        // Restore the user's split instead of falling back to content width.
        Vue.watch(() => props.editorMode, mode => {
            if (props.show && mode === 'form') {
                Vue.nextTick(applySplitRatio);
            }
        });
        Vue.watch(() => props.filteredResponsePicker, list => {
            if (!props.responseDropdownOpen) return;
            const selectedIndex = list.findIndex(response => response.id === props.form.responseId);
            responsePickerActiveIndex.value = selectedIndex >= 0 ? selectedIndex : (list.length ? 0 : -1);
        });
        Vue.watch(() => props.responseDropdownOpen, open => {
            if (!open) responsePickerActiveIndex.value = -1;
        });
        Vue.watch(() => props.form.faultType, faultType => {
            if (!faultType || faultType === 'NONE') return;
            props.form.action = 'MOCK';
            props.form.sseEnabled = false;
        });
        Vue.watch(() => [props.formErrors?.delayMs, props.formErrors?.maxDelayMs], errors => {
            if (!props.show || !errors.some(Boolean)) return;
            if (ruleMode.value === 'FORWARD') forwardAdvancedOpen.value = true;
            else if (ruleMode.value === 'FAULT') faultAdvancedOpen.value = true;
            else mockAdvancedOpen.value = true;
        });
        Vue.watch(() => [props.form.protocol, props.form.action, props.form.faultType], () => {
            if (!props.show || !hasAdvancedTiming()) return;
            if (ruleMode.value === 'FORWARD') forwardAdvancedOpen.value = true;
            else if (ruleMode.value === 'FAULT') faultAdvancedOpen.value = true;
            else mockAdvancedOpen.value = true;
        });
        // A closed editor, or one showing another rule, starts with the normal layout.
        Vue.watch(() => [props.show, props.editing?.id], () => { contentExpanded.value = false; });
        Vue.onMounted(() => document.addEventListener('pointerdown', rememberOutsideInteraction, true));
        Vue.onBeforeUnmount(() => {
            document.removeEventListener('pointerdown', rememberOutsideInteraction, true);
            if (previousFocus instanceof HTMLElement && document.contains(previousFocus)) previousFocus.focus();
        });
        return {
            conditionTotal, matchModeOptions, hasLegacyConditions, legacyNotSimple, doubleEqualsConditions,
            dialogRef, responsePickerLaunch, responsePickerInput, responsePickerActiveIndex, contentExpanded, responsePickerResults, showPreviewViewer, editResponseLabel, templateMenuItems,
            responseOptionId, openResponsePicker, closeResponsePicker, toggleResponsePicker, selectResponse,
            onResponsePickerKeydown, onResponseSearchInput, clearResponseSearch, onDialogKeydown, saveShortcutKey, sseEditor, sseBulkPending, requestSave,
            selectedResponse, forwardSelection, availableHttpTargetConnections, defaultHttpTargetConnection,
            availableJmsTargetConnections, defaultJmsTargetConnection, targetDisplayName,
            ruleMode, ruleModeOptions, editorModeTabs, protocolOptions, responseModeOptions, methodOptions,
            responseTypeOptions, ruleModeSummary, ruleSettingsSummary,
            responsePickerFilterOptions, setResponseMode,
            ruleModeDescription, faultEnabled, faultBehaviorHint, faultConnectionResetLabel,
            selectedForwardTarget, forwardSourceSummary, forwardTargetLabel, forwardDestinationUrl,
            pathHasVariables, pathTemplateHint, togglePathTemplate, ruleTestPath,
            forwardOverridesCount, forwardOverridePath,
            forwardSetHeaderRows, addForwardSetHeader, removeForwardSetHeader, syncForwardSetHeaders, forwardRemoveHeadersText,
            forwardSetQueryRows, addForwardSetQuery, removeForwardSetQuery, syncForwardSetQuery, forwardRemoveQueryText,
            mockAdvancedOpen, forwardAdvancedOpen, faultAdvancedOpen,
            delaySummary, mockAdvancedSummary, forwardAdvancedSummary, faultAdvancedSummary,
            setMockAdvancedOpen, setForwardAdvancedOpen, setFaultAdvancedOpen,
            splitterDragging, splitRatio, startSplitterDrag, resizeSplitterBy,
            parseTags, parseHeaders, fmtTime, fmtSize,
        };
    },
    template: /* html */`
    <ui-modal-transition>
    <div class="modal-overlay" v-if="show" :style="maximized?'padding:0':''" @keydown="onDialogKeydown">
        <div ref="dialogRef" class="modal-box rule-modal-fullscreen workspace-modal" :class="{maximized:maximized}" role="dialog" aria-modal="true" aria-labelledby="ruleEditorTitle" tabindex="-1">
            <div class="modal-header">
                <div class="rule-modal-heading-area">
                    <div class="modal-heading">
                        <h2 id="ruleEditorTitle">{{editing ? t('modal.editRule') : t('modal.addRule')}}</h2>
                        <label class="rule-modal-name">
                            <span class="visually-hidden">{{t('modal.ruleDescription')}}</span>
                            <input id="ruleDescription" v-model="form.description" :placeholder="t('modal.ruleNamePlaceholder')" maxlength="255" autocomplete="off">
                        </label>
                        <p class="rule-modal-context">
                            <span class="rule-method" :data-method="form.protocol==='HTTP' ? (form.method || 'GET') : null" :data-protocol="form.protocol">{{form.protocol==='HTTP' ? (form.method || 'GET') : 'JMS'}}</span>
                            <code v-if="form.matchKey">{{form.matchKey}}</code>
                            <span v-else class="rule-modal-context__pending">{{form.protocol==='HTTP' ? t('modal.pathPending') : t('modal.queuePending')}}</span>
                            <span v-if="conditionTotal" class="rule-modal-context__chip">{{t('modal.conditionSummary', {count: conditionTotal})}}</span>
                            <i class="bi bi-arrow-right" aria-hidden="true"></i>
                            <span class="rule-modal-context__result">{{ruleModeSummary}}</span>
                        </p>
                    </div>
                </div>
                <div class="rule-modal-actions">
                    <div class="rule-state-controls" role="group" :aria-label="t('modal.ruleState')">
                        <span class="rule-switch" @click="form.enabled=!form.enabled">
                            <ui-toggle :checked="form.enabled" :aria-label="t('modal.formEnabled')" @toggle="form.enabled=!form.enabled"></ui-toggle>
                            <span>{{t('modal.formEnabled')}}</span>
                        </span>
                        <span class="rule-switch" :title="t('modal.protectedTooltip')" @click="form.isProtected=!form.isProtected">
                            <ui-toggle :checked="form.isProtected" :aria-label="t('modal.formProtected')" @toggle="form.isProtected=!form.isProtected"></ui-toggle>
                            <span>{{t('modal.formProtected')}}</span>
                        </span>
                    </div>
                    <span class="rule-modal-actions__divider" aria-hidden="true"></span>
                    <ui-tabs class="rule-editor-mode-switch" :inert="saving" variant="compact" :model-value="editorMode"
                        :items="editorModeTabs" :aria-label="t('modal.settingMode')"
                        @update:model-value="$emit('change-editor-mode',$event)"></ui-tabs>
                    <span class="rule-modal-actions__divider" aria-hidden="true"></span>
                    <ui-button class="close-btn" @click="$emit('update:maximized',!maximized)" :title="maximized ? t('modal.restoreWindow') : t('modal.fullscreen')" :aria-label="maximized ? t('modal.restoreWindow') : t('modal.fullscreen')"><i class="bi" :class="maximized?'bi-fullscreen-exit':'bi-arrows-fullscreen'"></i></ui-button>
                    <ui-button class="close-btn" :disabled="saving" @click="$emit('close')" :aria-label="t('modal.cancel')"><i class="bi bi-x-lg"></i></ui-button>
                </div>
            </div>
            <div v-if="editorMode==='form'" class="modal-body rule-editor" :inert="saving" :aria-busy="saving" :class="{'is-content-expanded': contentExpanded}">
                <!-- Left: match condition + test -->
                <div class="rule-left">
                    <div class="rule-pane-heading" data-tour="protocol">
                        <span class="rule-pane-title-row">
                            <strong>{{t('modal.requestPane')}}</strong>
                            <span class="rule-pane-hint">{{t('modal.requestPaneHint')}}</span>
                        </span>
                        <ui-choice-group class="rule-protocol-options" option-class="rule-protocol-option" variant="compact"
                            :model-value="form.protocol" :options="protocolOptions" :aria-label="t('modal.protocolLabel')"
                            @update:model-value="$emit('set-protocol',$event)"></ui-choice-group>
                    </div>
                    <!-- Matching path -->
                    <div class="form-block rule-protocol-slot" data-tour="match">
                        <div v-if="form.protocol==='HTTP'" key="http" class="rule-protocol-fields">
                            <!-- Method and path read as one request line, like the header ("GET /api/orders"). -->
                            <div class="rule-request-line">
                                <div class="form-group form-group--tight">
                                    <label class="form-label">{{t('modal.method')}} <span class="required">*</span></label>
                                    <ui-choice-group class="method-group" option-class="method-btn" variant="compact"
                                        v-model="form.method" :options="methodOptions" :aria-label="t('modal.method')"></ui-choice-group>
                                    <div v-if="formErrors.method" class="invalid-feedback validation-message--visible">{{formErrors.method}}</div>
                                </div>
                                <div class="form-group form-group--tight">
                                    <div class="rule-path-label">
                                        <label class="form-label" for="rule-http-path">{{t('modal.pathLabel')}} <span class="required">*</span></label>
                                        <span v-if="pathHasVariables" class="rule-switch" :title="pathTemplateHint" @click="togglePathTemplate">
                                            <ui-toggle :checked="form.pathTemplate!==false" :aria-label="t('modal.pathTemplate')" @toggle="togglePathTemplate"></ui-toggle>
                                            <span>{{t('modal.pathTemplate')}}</span>
                                        </span>
                                        <span v-else class="rule-path-hint">{{t('modal.pathHint')}}</span>
                                    </div>
                                    <input id="rule-http-path" class="form-control rule-path-input" v-model="form.matchKey" :class="{'is-invalid':formErrors.matchKey}" placeholder="/api/users/{id}">
                                    <div v-if="formErrors.matchKey" class="invalid-feedback validation-message--visible">{{formErrors.matchKey}}</div>
                                </div>
                            </div>
                            <div class="form-group form-group--flush">
                                <label class="form-label" for="rule-source-host">{{t('modal.sourceHostMatch')}}</label>
                                <input id="rule-source-host" class="form-control" v-model="form.targetHost" placeholder="api.example.com">
                                <div class="sub-info source-host-hint">{{t('modal.sourceHostMatchHint')}}</div>
                            </div>
                        </div>
                        <div v-else key="jms" class="rule-protocol-fields">
                            <!-- Same rhythm as HTTP: the destination first (monospace like the path), then the secondary field. -->
                            <div class="form-group rule-queue-field">
                                <label class="form-label" for="rule-jms-queue">{{t('modal.queue')}} <span class="required">*</span></label>
                                <input id="rule-jms-queue" class="form-control rule-path-input" v-model="form.matchKey" :class="{'is-invalid':formErrors.matchKey}" placeholder="QUEUE.NAME">
                                <div v-if="formErrors.matchKey" class="invalid-feedback validation-message--visible">{{formErrors.matchKey}}</div>
                                <div class="sub-info source-host-hint">{{t('modal.queueMatchHint')}}</div>
                            </div>
                            <!-- Replies go where the request asks (JMSReplyTo); shown, not edited, in the input's place. -->
                            <div class="form-group form-group--flush">
                                <span class="form-label">{{t('modal.replyQueue')}}</span>
                                <p class="rule-readonly-value"><code>JMSReplyTo</code><span>{{t('modal.replyQueueFromRequest')}}</span></p>
                            </div>
                        </div>
                    </div>
                    <!-- Condition matched -->
                    <div class="form-block" data-tour="conditions">
                        <div class="form-block-header">
                            {{t('modal.conditionMatch')}}<span class="form-block-hint">{{matchMode === 'advanced' ? t('match.advancedHint') : t('modal.conditionAllMatch')}}</span>
                            <ui-badge v-if="conditionTotal" class="badge badge-muted">{{conditionTotal}}</ui-badge>
                            <ui-segmented-control class="ms-auto match-mode-switch" :model-value="matchMode" name="matchMode" size="compact"
                                :options="matchModeOptions" :aria-label="t('match.modeLabel')"
                                @update:model-value="$emit('set-match-mode', $event)"></ui-segmented-control>
                        </div>
                        <div v-if="matchSwitchPending" class="match-switch-confirm" role="alert">
                            <i class="bi bi-exclamation-triangle" aria-hidden="true"></i>
                            <span>{{t('match.switchToSimpleWarning')}}</span>
                            <ui-button type="button" variant="danger" size="compact" @click="$emit('confirm-match-simple')">{{t('match.switchToSimpleConfirm')}}</ui-button>
                            <ui-button type="button" variant="secondary" size="compact" @click="$emit('cancel-match-simple')">{{t('confirm.cancel')}}</ui-button>
                        </div>
                        <div v-if="matchMode === 'advanced' && matchTree" class="match-builder">
                            <div v-if="matchError" class="match-error" role="alert"><i class="bi bi-exclamation-circle" aria-hidden="true"></i> {{matchError}}</div>
                            <p v-if="hasLegacyConditions" class="match-legacy-hint"><i class="bi bi-info-circle" aria-hidden="true"></i> {{t(legacyNotSimple ? 'match.legacyNotSimpleNote' : 'match.legacyNote')}}</p>
                            <match-tree-node :node="matchTree" :sources="matchSources" root></match-tree-node>
                            <div v-if="doubleEqualsConditions.length" class="cond-warning" role="status"><i class="bi bi-exclamation-triangle" aria-hidden="true"></i> {{t('match.doubleEqualsWarning', {conditions: doubleEqualsConditions.join(', ')})}}</div>
                            <div v-if="showBodyConditionWarning" class="cond-warning"><i class="bi bi-info-circle"></i> {{t('modal.bodyConditionWarning', {method: form.method})}}</div>
                        </div>
                        <div v-else class="cond-builder">
                            <div v-for="(c,i) in conditions" :key="i" class="cond-row">
                                <select v-if="form.protocol==='HTTP'" class="form-control cond-type" v-model="c.type" :aria-label="t('modal.conditionTypeLabel',{index:i+1})">
                                    <option value="body">{{t('modal.condFieldBody')}}</option>
                                    <option value="query">{{t('modal.condFieldQuery')}}</option>
                                    <option value="header">{{t('modal.condFieldHeader')}}</option>
                                </select>
                                <input class="form-control" v-model="c.field" :aria-label="t('modal.conditionFieldLabel',{index:i+1})" :placeholder="c.type==='query' ? t('modal.condPlaceholderParam') : c.type==='header' ? t('modal.condPlaceholderHeader') : t('modal.condPlaceholderField')">
                                <select class="form-control cond-op" v-model="c.operator" :aria-label="t('modal.conditionOperatorLabel',{index:i+1})">
                                    <option value="=">=</option>
                                    <option value="!=">!=</option>
                                    <option value="*=">*=</option>
                                    <option value="~=">~=</option>
                                </select>
                                <input class="form-control" v-model="c.value" :aria-label="t('modal.conditionValueLabel',{index:i+1})" :placeholder="t('modal.condPlaceholderValue')">
                                <button type="button" class="cond-remove" @click="$emit('remove-condition',i)" :aria-label="t('modal.removeConditionLabel',{index:i+1})" :title="t('modal.removeConditionLabel',{index:i+1})"><i class="bi bi-x" aria-hidden="true"></i></button>
                            </div>
                            <div class="cond-builder-actions" :class="{'is-empty':!conditions.length}">
                                <span v-if="!conditions.length" class="sub-info">{{t('rules.noCondition')}}</span>
                                <button type="button" class="cond-add" @click="$emit('add-condition')"><i class="bi bi-plus"></i> {{t('modal.addCondition')}}</button>
                            </div>
                            <div v-if="doubleEqualsConditions.length" class="cond-warning" role="status"><i class="bi bi-exclamation-triangle" aria-hidden="true"></i> {{t('match.doubleEqualsWarning', {conditions: doubleEqualsConditions.join(', ')})}}</div>
                            <div v-if="showBodyConditionWarning" class="cond-warning"><i class="bi bi-info-circle"></i> {{t('modal.bodyConditionWarning', {method: form.method})}}</div>
                        </div>
                    </div>
                    <!-- Rule setting: priority, label and situation matching, normal collapse -->
                    <details class="form-block rule-settings-disclosure">
                        <summary class="form-block-header rule-settings-summary">
                            <i class="bi bi-chevron-right rule-settings-chevron" aria-hidden="true"></i>{{t('modal.ruleSettings')}}<span class="form-block-hint">{{ruleSettingsSummary}}</span>
                        </summary>
                        <div class="rule-info-grid">
                            <div class="form-group">
                                <div class="form-label-row">
                                    <label class="form-label" for="rulePriority">{{t('modal.priority')}}</label>
                                    <button type="button" class="help-tooltip tooltip-align-start" :data-tooltip="t('modal.priorityTooltip')" :aria-label="t('modal.priority') + '：' + t('modal.priorityTooltip')" @keydown.esc="$event.currentTarget.blur()">
                                        <i class="bi bi-question-circle" aria-hidden="true"></i>
                                    </button>
                                </div>
                                <input id="rulePriority" type="number" class="form-control" v-model.number="form.priority" min="0" step="1" placeholder="0">
                            </div>
                        </div>
                        <div>
                            <label class="form-label">{{t('modal.tags')}}</label>
                            <div class="meta-tags">
                                <span v-for="(v,k) in parseTags(form.tags)" :key="k" class="tag-chip">
                                    <span class="tag-key">{{k}}</span><span class="tag-val">{{v}}</span>
                                    <button type="button" class="tag-chip-remove" @click="$emit('remove-tag',k)" :aria-label="t('modal.removeTag', {key:k})" :title="t('modal.removeTag', {key:k})"><i class="bi bi-x" aria-hidden="true"></i></button>
                                </span>
                                <div class="tag-add-inline">
                                    <input v-model="newTag.key" :placeholder="t('modal.tagKeyPlaceholder')" :aria-label="t('modal.tagKeyPlaceholder')" @keyup.enter="$emit('add-tag')">
                                    <span class="tag-sep">:</span>
                                    <input v-model="newTag.value" :placeholder="t('modal.tagValuePlaceholder')" :aria-label="t('modal.tagValuePlaceholder')" @keyup.enter="$emit('add-tag')">
                                    <button type="button" @click="$emit('add-tag')" :aria-label="t('modal.addTag')" :title="t('modal.addTag')"><i class="bi bi-plus" aria-hidden="true"></i></button>
                                </div>
                            </div>
                        </div>
                        <!-- Scenario matching is a condition; the resulting state transition lives in the response pane. -->
                        <div v-if="scenarioEnabled" class="scenario-match-settings">
                            <span class="form-label">{{t('modal.scenarioMatch')}}</span>
                            <div class="scenario-match-fields">
                                <div class="form-group">
                                    <label class="form-label" for="ruleScenarioName">{{t('modal.scenarioName')}}</label>
                                    <input id="ruleScenarioName" class="form-control" v-model.trim="form.scenarioName" :placeholder="t('modal.optional')" maxlength="100" :class="{'is-invalid':formErrors.scenarioName}">
                                </div>
                                <div class="form-group">
                                    <label class="form-label" for="ruleRequiredScenarioState">{{t('modal.requiredState')}}</label>
                                    <input id="ruleRequiredScenarioState" class="form-control" v-model.trim="form.requiredScenarioState" :placeholder="t('modal.scenarioStatePlaceholder')" maxlength="100" :disabled="!form.scenarioName">
                                </div>
                            </div>
                            <div v-if="formErrors.scenarioName" class="invalid-feedback scenario-field-error">{{formErrors.scenarioName}}</div>
                        </div>
                    </details>
                </div>
                <!-- Drag divider -->
                <div class="rule-splitter" :class="{dragging:splitterDragging}"
                    role="separator" aria-orientation="vertical" :aria-label="t('modal.resizeRulePanes')"
                    aria-valuemin="15" aria-valuemax="65" :aria-valuenow="Math.round(splitRatio*100)" tabindex="0"
                    @mousedown="startSplitterDrag"
                    @keydown.left.prevent="resizeSplitterBy(-0.02)"
                    @keydown.right.prevent="resizeSplitterBy(0.02)"></div>
                <!-- Right: processing mode and corresponding settings after the rule hits -->
                <div class="rule-right">
                    <div class="rule-right-content" :inert="responseDropdownOpen ? '' : null" :aria-hidden="responseDropdownOpen ? 'true' : undefined">
                    <div class="rule-pane-heading">
                        <span class="rule-pane-title-row">
                            <strong>{{t('modal.responsePane')}}</strong>
                            <span class="rule-pane-hint">{{t('modal.responsePaneHint')}}</span>
                        </span>
                        <div class="result-primary-row">
                            <ui-segmented-control v-model="ruleMode" name="ruleMode" size="compact"
                                :options="ruleModeOptions" :aria-label="t('modal.ruleMode')"
                                :description="ruleModeDescription"></ui-segmented-control>
                        </div>
                    </div>
                    <!-- The control keeps the description for screen readers; this line shows it under the pane heading. -->
                    <p class="rule-mode-description" aria-hidden="true">{{ruleModeDescription}}</p>
                        <div v-if="ruleMode==='FORWARD'" key="forward" class="form-block forward-settings">
                            <div class="form-block-header">{{t('modal.forwardTarget')}}</div>
                            <div class="form-group forward-connection-field">
                                <label class="form-label" for="ruleForwardConnection">{{form.protocol==='JMS' ? t('modal.forwardJmsConnection') : t('modal.forwardConnection')}}</label>
                                <div class="forward-connection-select" :class="{'is-invalid':formErrors.httpTargetConnectionId||formErrors.jmsTargetConnectionId}">
                                    <select id="ruleForwardConnection" class="form-control forward-connection-select-control" v-model="forwardSelection">
                                        <option v-if="form.protocol==='HTTP'" value="ORIGINAL_HOST">{{t('modal.forwardOriginalHost')}}</option>
                                        <option v-if="form.protocol==='HTTP'" value="DEFAULT_CONNECTION" :disabled="!defaultHttpTargetConnection">{{t('modal.forwardDefaultConnection')}}{{defaultHttpTargetConnection ? ' · '+defaultHttpTargetConnection.name : ' · '+t('modal.forwardDefaultMissing')}}</option>
                                        <option v-if="form.protocol==='JMS'" value="DEFAULT_CONNECTION" :disabled="!defaultJmsTargetConnection">{{t('modal.forwardDefaultJmsConnection')}}{{defaultJmsTargetConnection ? ' · '+targetDisplayName(defaultJmsTargetConnection) : ' · '+t('modal.forwardDefaultMissing')}}{{defaultJmsTargetConnection?.legacy ? ' · '+t('settings.jmsTargetForcedDefault') : ''}}</option>
                                        <option v-for="target in (form.protocol==='JMS' ? availableJmsTargetConnections : availableHttpTargetConnections)" :key="target.id" :value="'CONNECTION:'+target.id" :disabled="!target.enabled">
                                            {{target.name}} · {{form.protocol==='JMS' ? target.serverUrl+' · '+target.queueName : target.baseUrl}}{{target.enabled ? '' : ' · '+t('modal.connectionDisabled')}}
                                        </option>
                                    </select>
                                    <span class="forward-connection-select-indicator" aria-hidden="true"><i class="bi bi-chevron-down"></i></span>
                                </div>
                                <div v-if="formErrors.httpTargetConnectionId" class="invalid-feedback validation-message--visible">{{formErrors.httpTargetConnectionId}}</div>
                                <div v-if="formErrors.jmsTargetConnectionId" class="invalid-feedback validation-message--visible">{{formErrors.jmsTargetConnectionId}}</div>
                            </div>
                            <div v-if="form.protocol==='HTTP' && forwardSelection==='ORIGINAL_HOST'" class="form-group">
                                <label class="form-label" for="ruleForwardOriginalHost">{{t('modal.forwardOriginalHostOverride')}}</label>
                                <input id="ruleForwardOriginalHost" class="form-control" type="text"
                                    v-model.trim="form.forwardOriginalHost" maxlength="255" placeholder="api.example.com:443"
                                    aria-describedby="ruleForwardOriginalHostHint" autocomplete="off" spellcheck="false">
                                <div id="ruleForwardOriginalHostHint" class="sub-info source-host-hint">{{t('modal.forwardOriginalHostOverrideHint')}}</div>
                            </div>
                            <dl class="forward-summary" aria-live="polite">
                                <div class="forward-summary-row">
                                    <dt>{{form.protocol==='JMS' ? t('modal.forwardMatchedMessage') : t('modal.forwardMatchedRequest')}}</dt>
                                    <dd><code>{{forwardSourceSummary}}</code></dd>
                                </div>
                                <div class="forward-summary-row">
                                    <dt>{{t('modal.forwardUsesConnection')}}</dt>
                                    <dd>{{forwardTargetLabel}}</dd>
                                </div>
                                <div class="forward-summary-row">
                                    <dt>{{t('modal.forwardDestination')}}</dt>
                                    <dd><code>{{forwardDestinationUrl}}</code></dd>
                                </div>
                                <div v-if="form.protocol==='HTTP' && selectedForwardTarget" class="forward-summary-row">
                                    <dt>{{t('modal.httpsVerification')}}</dt>
                                    <dd>{{selectedForwardTarget.tlsVerificationEnabled ? t('settings.tlsModeStrict') : t('settings.tlsModeCompatibility')}}</dd>
                                </div>
                            </dl>
                            <details class="result-advanced-disclosure" :open="forwardAdvancedOpen" @toggle="setForwardAdvancedOpen">
                                <summary>
                                    <span class="result-advanced-summary-icon"><i class="bi bi-sliders" aria-hidden="true"></i></span>
                                    <span class="result-advanced-summary-copy">
                                        <strong>{{t('modal.advancedSettings')}}</strong>
                                        <small>{{forwardAdvancedSummary}}</small>
                                    </span>
                                    <i class="bi bi-chevron-down result-advanced-chevron" aria-hidden="true"></i>
                                </summary>
                                <div class="result-advanced-content">
                                    <div class="result-delay-group">
                                        <span class="result-advanced-field-title">{{t('modal.forwardDelay')}}</span>
                                        <div class="result-delay-inputs">
                                            <div class="form-group">
                                                <label class="visually-hidden" for="forwardDelayMs">{{t('modal.delayMinimum')}}</label>
                                                <div class="input-affix" :class="{'is-invalid':formErrors.delayMs}">
                                                    <span class="input-affix-prefix" aria-hidden="true">{{t('modal.delayMinimumShort')}}</span>
                                                    <input id="forwardDelayMs" type="number" class="form-control" v-model.number="form.delayMs" min="0" placeholder="0">
                                                    <span class="input-affix-postfix" aria-hidden="true">ms</span>
                                                </div>
                                                <div v-if="formErrors.delayMs" class="invalid-feedback result-field-error">{{formErrors.delayMs}}</div>
                                            </div>
                                            <div class="form-group">
                                                <label class="visually-hidden" for="forwardMaxDelayMs">{{t('modal.delayMaximum')}}</label>
                                                <div class="input-affix" :class="{'is-invalid':formErrors.maxDelayMs}">
                                                    <span class="input-affix-prefix" aria-hidden="true">{{t('modal.delayMaximumShort')}}</span>
                                                    <input id="forwardMaxDelayMs" type="number" class="form-control" v-model.number="form.maxDelayMs" min="0" :placeholder="t('modal.delayFixedHint')">
                                                    <span class="input-affix-postfix" aria-hidden="true">ms</span>
                                                </div>
                                                <div v-if="formErrors.maxDelayMs" class="invalid-feedback result-field-error">{{formErrors.maxDelayMs}}</div>
                                            </div>
                                        </div>
                                    </div>
                                    <div v-if="form.protocol==='HTTP'" class="forward-overrides-section">
                                        <div class="form-group">
                                            <label class="form-label" for="ruleForwardOverridePath">{{t('modal.forwardOverridePath')}}</label>
                                            <input id="ruleForwardOverridePath" class="form-control" type="text"
                                                v-model="forwardOverridePath" maxlength="2048" placeholder="/v2/orders"
                                                autocomplete="off" spellcheck="false">
                                            <div class="sub-info source-host-hint">{{t('modal.forwardOverridePathHint')}}</div>
                                        </div>
                                        <div class="form-group">
                                            <div class="forward-kv-header">
                                                <span class="form-label">{{t('modal.forwardSetHeaders')}}</span>
                                                <ui-button variant="secondary" size="compact" @click="addForwardSetHeader"><i class="bi bi-plus-lg"></i> {{t('modal.forwardAddRow')}}</ui-button>
                                            </div>
                                            <div v-for="(row, idx) in forwardSetHeaderRows" :key="'fh-'+idx" class="forward-kv-row">
                                                <input type="text" class="form-control" v-model="row.key" @input="syncForwardSetHeaders" :placeholder="t('modal.condPlaceholderHeader')" autocomplete="off" spellcheck="false">
                                                <input type="text" class="form-control" v-model="row.value" @input="syncForwardSetHeaders" :placeholder="t('modal.condPlaceholderValue')" autocomplete="off" spellcheck="false">
                                                <ui-button variant="danger" @click="removeForwardSetHeader(idx)" :aria-label="t('modal.removeConditionLabel',{index:idx+1})"><i class="bi bi-x-lg"></i></ui-button>
                                            </div>
                                        </div>
                                        <div class="form-group">
                                            <label class="form-label" for="ruleForwardRemoveHeaders">{{t('modal.forwardRemoveHeaders')}}</label>
                                            <input id="ruleForwardRemoveHeaders" class="form-control" type="text"
                                                v-model="forwardRemoveHeadersText" placeholder="X-Debug-Token, X-Trace-Id"
                                                autocomplete="off" spellcheck="false">
                                        </div>
                                        <div class="form-group">
                                            <div class="forward-kv-header">
                                                <span class="form-label">{{t('modal.forwardSetQuery')}}</span>
                                                <ui-button variant="secondary" size="compact" @click="addForwardSetQuery"><i class="bi bi-plus-lg"></i> {{t('modal.forwardAddRow')}}</ui-button>
                                            </div>
                                            <div v-for="(row, idx) in forwardSetQueryRows" :key="'fq-'+idx" class="forward-kv-row">
                                                <input type="text" class="form-control" v-model="row.key" @input="syncForwardSetQuery" :placeholder="t('modal.condPlaceholderParam')" autocomplete="off" spellcheck="false">
                                                <input type="text" class="form-control" v-model="row.value" @input="syncForwardSetQuery" :placeholder="t('modal.condPlaceholderValue')" autocomplete="off" spellcheck="false">
                                                <ui-button variant="danger" @click="removeForwardSetQuery(idx)" :aria-label="t('modal.removeConditionLabel',{index:idx+1})"><i class="bi bi-x-lg"></i></ui-button>
                                            </div>
                                        </div>
                                        <div class="form-group">
                                            <label class="form-label" for="ruleForwardRemoveQuery">{{t('modal.forwardRemoveQuery')}}</label>
                                            <input id="ruleForwardRemoveQuery" class="form-control" type="text"
                                                v-model="forwardRemoveQueryText" placeholder="mock, debug"
                                                autocomplete="off" spellcheck="false">
                                        </div>
                                    </div>
                                </div>
                            </details>
                            <div class="page-context-note forward-behavior-note">
                                <i class="bi bi-info-circle"></i>
                                <span>{{form.protocol==='JMS' ? t('modal.forwardJmsNoMockHint') : (forwardSelection==='ORIGINAL_HOST' && !form.forwardOriginalHost ? t('modal.forwardOriginalHostRequired') : t('modal.forwardNoMockHint'))}}</span>
                            </div>
                        </div>
                        <div v-else-if="ruleMode==='FAULT'" key="fault" class="form-block fault-settings">
                            <div class="form-block-header">{{t('modal.faultSettings')}}</div>
                            <div class="fault-core-settings" :class="{'has-status':form.protocol==='HTTP' && form.faultType==='EMPTY_RESPONSE'}">
                                <div class="form-group">
                                    <label class="form-label" for="ruleFaultType">{{t('modal.faultType')}}</label>
                                    <select id="ruleFaultType" class="form-control" v-model="form.faultType">
                                        <option value="CONNECTION_RESET">{{faultConnectionResetLabel}}</option>
                                        <option value="EMPTY_RESPONSE">{{t('modal.faultEmptyResponse')}}</option>
                                    </select>
                                </div>
                                <div v-if="form.protocol==='HTTP' && form.faultType==='EMPTY_RESPONSE'" class="form-group">
                                    <label class="form-label" for="faultStatus">{{t('modal.statusCode')}}</label>
                                    <input id="faultStatus" type="number" class="form-control" v-model.number="form.status" min="100" max="599" :class="{'is-invalid':formErrors.status}">
                                    <div v-if="formErrors.status" class="invalid-feedback result-field-error">{{formErrors.status}}</div>
                                </div>
                            </div>
                            <div class="page-context-note fault-behavior-note" role="note" aria-live="polite">
                                <i class="bi bi-info-circle" aria-hidden="true"></i>
                                <span>{{faultBehaviorHint}} {{t('modal.faultResponseDiscardHint')}}</span>
                            </div>
                            <details class="result-advanced-disclosure" :open="faultAdvancedOpen" @toggle="setFaultAdvancedOpen">
                                <summary>
                                    <span class="result-advanced-summary-icon"><i class="bi bi-sliders" aria-hidden="true"></i></span>
                                    <span class="result-advanced-summary-copy">
                                        <strong>{{t('modal.advancedSettings')}}</strong>
                                        <small>{{faultAdvancedSummary}}</small>
                                    </span>
                                    <i class="bi bi-chevron-down result-advanced-chevron" aria-hidden="true"></i>
                                </summary>
                                <div class="result-advanced-content">
                                    <div class="result-delay-group">
                                        <span class="result-advanced-field-title">{{t('modal.faultDelay')}}</span>
                                        <div class="result-delay-inputs">
                                            <div class="form-group">
                                                <label class="visually-hidden" for="faultDelayMs">{{t('modal.delayMinimum')}}</label>
                                                <div class="input-affix" :class="{'is-invalid':formErrors.delayMs}">
                                                    <span class="input-affix-prefix" aria-hidden="true">{{t('modal.delayMinimumShort')}}</span>
                                                    <input id="faultDelayMs" type="number" class="form-control" v-model.number="form.delayMs" min="0" placeholder="0">
                                                    <span class="input-affix-postfix" aria-hidden="true">ms</span>
                                                </div>
                                                <div v-if="formErrors.delayMs" class="invalid-feedback result-field-error">{{formErrors.delayMs}}</div>
                                            </div>
                                            <div class="form-group">
                                                <label class="visually-hidden" for="faultMaxDelayMs">{{t('modal.delayMaximum')}}</label>
                                                <div class="input-affix" :class="{'is-invalid':formErrors.maxDelayMs}">
                                                    <span class="input-affix-prefix" aria-hidden="true">{{t('modal.delayMaximumShort')}}</span>
                                                    <input id="faultMaxDelayMs" type="number" class="form-control" v-model.number="form.maxDelayMs" min="0" :placeholder="t('modal.delayFixedHint')">
                                                    <span class="input-affix-postfix" aria-hidden="true">ms</span>
                                                </div>
                                                <div v-if="formErrors.maxDelayMs" class="invalid-feedback result-field-error">{{formErrors.maxDelayMs}}</div>
                                            </div>
                                        </div>
                                    </div>
                                </div>
                            </details>
                        </div>
                    <!-- Response mode + unified selector -->
                    <div v-else key="mock" class="form-block mock-result-settings" data-tour="response">
                        <!-- Response shape: status code and general/SSE streaming (SSE describes the response, so it is placed here) -->
                        <div v-if="form.protocol==='HTTP'" key="http" class="response-status-row">
                            <div class="response-status-field">
                                <label for="ruleStatus">{{t('modal.statusCode')}}</label>
                                <input id="ruleStatus" type="number" class="form-control" v-model.number="form.status" min="100" max="599" :class="{'is-invalid':formErrors.status}">
                                <div v-if="formErrors.status" class="invalid-feedback result-field-error">{{formErrors.status}}</div>
                            </div>
                            <ui-choice-group class="protocol-switch response-type-choice" option-class="protocol-btn" variant="compact"
                                :model-value="!!form.sseEnabled" :options="responseTypeOptions" :aria-label="t('modal.responseType')"
                                @update:model-value="form.sseEnabled=$event"></ui-choice-group>
                        </div>
                        <div v-else key="jms" class="response-status-row response-status-row--jms">
                            <span class="response-reply-label">{{t('modal.jmsReplyLabel')}}</span>
                            <code class="response-reply-type">TextMessage</code>
                            <span class="sub-info">{{t('modal.jmsReplyHint')}}</span>
                        </div>
                        <!-- Source of response content: use existing response or create new one -->
                        <div class="response-mode-toolbar">
                            <span class="response-mode-label">{{t('modal.responseMode')}}</span>
                            <ui-choice-group class="protocol-switch" option-class="protocol-btn" variant="compact"
                                :model-value="form.responseMode" :options="responseModeOptions" :aria-label="t('modal.responseMode')"
                                @update:model-value="setResponseMode"></ui-choice-group>
                        </div>
                        <div v-if="form.responseMode==='new'" class="mock-core-fields">
                            <div class="form-group result-description-field">
                                <label class="form-label" for="ruleResponseDescription">{{t('modal.responseDescription')}}</label>
                                <input id="ruleResponseDescription" class="form-control" v-model="form.responseDescription" :placeholder="t('modal.responseDescription')" maxlength="255">
                            </div>
                        </div>
                        <div v-if="form.responseMode==='existing'" class="response-existing-panel" :class="{'has-selection':form.responseId}">
                            <div v-if="form.responseId" class="response-picker-heading">
                                <strong>{{t('modal.currentSelection')}}</strong>
                            </div>
                            <!-- Selected response -->
                            <div v-if="form.responseId" class="response-selected-card">
                                <div class="response-selected-content">
                                    <strong class="response-selected-desc">{{selectedResponse?.description||t('responses.noDescription')}}</strong>
                                    <div class="response-selected-meta">
                                        <code>#{{form.responseId}}</code>
                                        <span>{{selectedResponse?.contentType==='SSE' ? 'SSE' : t('modal.responseTypeGeneral')}}</span>
                                        <span>{{fmtSize(selectedResponse?.bodySize||0)}}</span>
                                        <span v-if="selectedResponse?.usageCount">{{t('modal.rulesUsing', {count: selectedResponse.usageCount})}}</span>
                                    </div>
                                    <div v-if="(selectedResponse?.usageCount||previewResponseUsageCount) > 1 || (form.sseEnabled && selectedResponse?.contentType!=='SSE')" class="response-selection-warnings">
                                        <span v-if="(selectedResponse?.usageCount||previewResponseUsageCount) > 1" class="response-shared-warning" :title="t('modal.modifyAffectsAll')"><i class="bi bi-exclamation-triangle" aria-hidden="true"></i>{{t('modal.sharedCount', {count: selectedResponse?.usageCount||previewResponseUsageCount})}}</span>
                                        <span v-if="form.sseEnabled && selectedResponse?.contentType!=='SSE'" class="response-shared-warning" :title="t('modal.notSseTooltip')"><i class="bi bi-exclamation-triangle" aria-hidden="true"></i>{{t('modal.notSse')}}</span>
                                    </div>
                                </div>
                                <div class="response-selected-actions">
                                    <ui-button ref="responsePickerLaunch" type="button" variant="secondary" size="compact" icon-only class="response-picker-change" @click="toggleResponsePicker" aria-controls="ruleResponsePickerDrawer" :aria-expanded="responseDropdownOpen" :title="t('modal.searchDifferentResponseLabel')" :aria-label="t('modal.searchDifferentResponseLabel')">
                                        <i class="bi bi-arrow-left-right" aria-hidden="true"></i>
                                    </ui-button>
                                    <ui-button type="button" variant="secondary" size="compact" icon-only @click="$emit('go-to-responses',form.responseId)" :title="t('modal.goToResponseManagement')" :aria-label="t('modal.goToResponseManagement')"><i class="bi bi-box-arrow-up-right"></i></ui-button>
                                    <ui-button type="button" variant="secondary" size="compact" icon-only @click="$emit('clear-response-selection')" :title="t('modal.clearSelection')" :aria-label="t('modal.clearSelection')"><i class="bi bi-x-lg"></i></ui-button>
                                </div>
                            </div>
                            <ui-button v-else ref="responsePickerLaunch" type="button" variant="secondary" class="response-picker-empty-launch" @click="toggleResponsePicker" aria-controls="ruleResponsePickerDrawer" :aria-expanded="responseDropdownOpen">
                                <i class="bi bi-search" aria-hidden="true"></i>{{t('modal.responsePickerDrawerTitle')}}
                            </ui-button>
                        </div>
                        <details class="result-advanced-disclosure" :open="mockAdvancedOpen" @toggle="setMockAdvancedOpen">
                            <summary>
                                <span class="result-advanced-summary-icon"><i class="bi bi-sliders" aria-hidden="true"></i></span>
                                <span class="result-advanced-summary-copy">
                                    <strong>{{t('modal.advancedSettings')}}</strong>
                                    <small>{{mockAdvancedSummary}}</small>
                                </span>
                                <i class="bi bi-chevron-down result-advanced-chevron" aria-hidden="true"></i>
                            </summary>
                            <div class="result-advanced-content" :class="{'has-headers':form.protocol==='HTTP'}">
                                <div class="result-delay-group">
                                    <span class="result-advanced-field-title">{{t('modal.responseDelay')}}</span>
                                    <div class="result-delay-inputs">
                                        <div class="form-group">
                                            <label class="visually-hidden" for="mockDelayMs">{{t('modal.delayMinimum')}}</label>
                                            <div class="input-affix" :class="{'is-invalid':formErrors.delayMs}">
                                                <span class="input-affix-prefix" aria-hidden="true">{{t('modal.delayMinimumShort')}}</span>
                                                <input id="mockDelayMs" type="number" class="form-control" v-model.number="form.delayMs" min="0" placeholder="0">
                                                <span class="input-affix-postfix" aria-hidden="true">ms</span>
                                            </div>
                                            <div v-if="formErrors.delayMs" class="invalid-feedback result-field-error">{{formErrors.delayMs}}</div>
                                        </div>
                                        <div class="form-group">
                                            <label class="visually-hidden" for="mockMaxDelayMs">{{t('modal.delayMaximum')}}</label>
                                            <div class="input-affix" :class="{'is-invalid':formErrors.maxDelayMs}">
                                                <span class="input-affix-prefix" aria-hidden="true">{{t('modal.delayMaximumShort')}}</span>
                                                <input id="mockMaxDelayMs" type="number" class="form-control" v-model.number="form.maxDelayMs" min="0" :placeholder="t('modal.delayFixedHint')">
                                                <span class="input-affix-postfix" aria-hidden="true">ms</span>
                                            </div>
                                            <div v-if="formErrors.maxDelayMs" class="invalid-feedback result-field-error">{{formErrors.maxDelayMs}}</div>
                                        </div>
                                    </div>
                                </div>
                                <div v-if="form.protocol==='HTTP'" class="result-headers-field">
                                    <span class="result-advanced-field-title">{{t('modal.responseHeaders')}}</span>
                                    <div class="meta-tags">
                                        <span v-for="(v,k) in parseHeaders(form.responseHeaders)" :key="k" class="tag-chip">
                                            <span class="tag-key">{{k}}</span><span class="tag-val">{{v}}</span>
                                            <button type="button" class="tag-chip-remove" @click="$emit('remove-header',k)" :aria-label="t('modal.removeResponseHeader', {key:k})" :title="t('modal.removeResponseHeader', {key:k})"><i class="bi bi-x" aria-hidden="true"></i></button>
                                        </span>
                                        <div class="tag-add-inline">
                                            <input v-model="newHeader.key" :placeholder="t('modal.condPlaceholderHeader')" :aria-label="t('modal.responseHeaderName')" @keyup.enter="$emit('add-header')">
                                            <span class="tag-sep">:</span>
                                            <input v-model="newHeader.value" :placeholder="t('modal.condPlaceholderValue')" :aria-label="t('modal.responseHeaderValue')" @keyup.enter="$emit('add-header')">
                                            <button type="button" @click="$emit('add-header')" :aria-label="t('modal.addResponseHeader')" :title="t('modal.addResponseHeader')"><i class="bi bi-plus"></i></button>
                                        </div>
                                    </div>
                                </div>
                            </div>
                        </details>
                    </div>
                    <!-- Response content -->
                    <div v-if="ruleMode==='MOCK'" class="form-block response-content-block">
                        <!-- SSE Table Editor -->
                        <sse-events-editor v-if="form.sseEnabled && form.protocol==='HTTP'" ref="sseEditor" class="sse-editor-wrap rule-sse-editor"
                            :events="sseEvents" :loop-enabled="!!form.sseLoopEnabled" @update:loop-enabled="form.sseLoopEnabled = $event"
                            :shared-count="form.responseMode==='existing' && form.responseId ? (selectedResponse?.usageCount || previewResponseUsageCount || 0) : 0"
                            :expanded="contentExpanded" @update:expanded="contentExpanded = $event"
                            :error="formErrors.responseBody"
                            @add="$emit('add-sse-event')" @remove="$emit('remove-sse-event', $event)" @replace="$emit('reorder-sse-events', $event)"></sse-events-editor>
                        <!-- Use existing response (not SSE) -->
                        <!-- The label, state and actions live in the viewer's own toolbar: one row above the body
                             instead of a header row plus a toolbar row. Secondary actions are icon buttons. -->
                        <div v-else-if="form.responseMode==='existing'" class="response-content-mode">
                            <div v-if="!showPreviewViewer" class="preview-toolbar">
                                <span class="response-content-label">{{t('modal.responseContent')}}</span>
                                <template v-if="form.responseId && !previewResponseLoading && !previewResponseLoadFailed">
                                    <span class="response-body-state"><i class="bi bi-file-earmark" aria-hidden="true"></i>{{t('modal.emptyResponseBody')}}</span>
                                    <ui-button v-if="!previewEditing" type="button" variant="quiet" size="compact" icon-only class="response-edit-toggle" @click="$emit('toggle-preview-editing')" :title="editResponseLabel" :aria-label="editResponseLabel"><i class="bi bi-pencil" aria-hidden="true"></i></ui-button>
                                </template>
                            </div>
                            <div v-if="form.responseId && previewResponseLoading" class="response-preview-loading loading-reveal"><i class="bi bi-hourglass-split spin"></i> {{t('modal.loadingResponse')}}</div>
                            <div v-else-if="form.responseId && previewResponseLoadFailed" class="response-preview-empty response-preview-error"><i class="bi bi-exclamation-circle" aria-hidden="true"></i><span>{{t('modal.responseLoadFailed')}}</span></div>
                            <div v-else-if="form.responseId" v-show="showPreviewViewer" class="response-preview-wrap">
                                <!-- One viewer for reading and editing (same toolbar as the drawers); it switches in place, so nothing blinks. -->
                                <ui-code-viewer class="rule-response-code" :class="{'is-warning': previewEditing}" fill :editable="previewEditing" :label="t('modal.responseContent')"
                                    :value="previewEditing ? (previewEditBody || '') : previewResponseBody"
                                    @update:value="$emit('update:preview-edit-body', $event)" @copy="$emit('copy-text', $event)">
                                    <template #lead>
                                        <span class="response-content-label">{{t('modal.responseContent')}}</span>
                                        <span v-if="previewEditing && previewResponseUsageCount > 1" class="response-shared-warning" :title="t('modal.modifyAffectsAll')"><i class="bi bi-exclamation-triangle" aria-hidden="true"></i>{{t('modal.sharedWarning', {count: previewResponseUsageCount})}}</span>
                                    </template>
                                    <template #tools>
                                        <ui-button v-if="!previewEditing" type="button" variant="quiet" size="compact" icon-only class="response-edit-toggle" @click="$emit('toggle-preview-editing')" :title="editResponseLabel" :aria-label="editResponseLabel"><i class="bi bi-pencil" aria-hidden="true"></i></ui-button>
                                        <ui-button v-else type="button" variant="quiet" size="compact" icon-only class="response-edit-toggle" @click="$emit('toggle-preview-editing')" :title="t('modal.cancelEdit')" :aria-label="t('modal.cancelEdit')"><i class="bi bi-x-lg" aria-hidden="true"></i></ui-button>
                                        <ui-button type="button" variant="quiet" size="compact" icon-only class="rule-response-expand" :aria-pressed="contentExpanded ? 'true' : 'false'" :title="contentExpanded ? t('modal.collapseContent') : t('modal.expandContent')" :aria-label="contentExpanded ? t('modal.collapseContent') : t('modal.expandContent')" @click="contentExpanded = !contentExpanded"><i class="bi" :class="contentExpanded ? 'bi-arrows-angle-contract' : 'bi-arrows-angle-expand'" aria-hidden="true"></i></ui-button>
                                        <ui-button v-if="previewEditing" type="button" variant="primary" size="compact" class="preview-save-action" @click="$emit('save-preview-response')" :disabled="previewSaving">
                                            <i class="bi" :class="previewSaving?'bi-hourglass-split':'bi-check-lg'" aria-hidden="true"></i>{{t('modal.saveResponse')}}
                                        </ui-button>
                                    </template>
                                </ui-code-viewer>
                            </div>
                            <div v-else class="response-preview-empty">{{t('modal.selectResponse')}}</div>
                        </div>
                        <!-- Create new response (not SSE) -->
                        <div v-else class="response-content-mode">
                            <ui-code-viewer class="rule-response-code" fill editable :label="t('modal.responseContent')" :placeholder="t('modal.responseBodyPlaceholder')"
                                :value="form.responseBody || ''" @update:value="form.responseBody = $event" @copy="$emit('copy-text', $event)">
                                <template #lead>
                                    <span class="response-content-label">{{t('modal.responseContent')}}</span>
                                    <span v-if="(form.responseBody?.length || 0) > 5242880" class="response-shared-warning" :title="t('modal.exceedCacheTooltip')"><i class="bi bi-exclamation-triangle" aria-hidden="true"></i>{{t('modal.exceedCacheThreshold')}}</span>
                                </template>
                                <template #tools>
                                    <!-- Templates fill the body, so they live with it: one menu instead of a row of buttons. -->
                                    <ui-row-menu v-if="form.protocol==='HTTP'" class="response-template-menu" icon="bi-lightning-charge" :label="t('modal.template')" :items="templateMenuItems" @select="$emit('apply-template', $event)"></ui-row-menu>
                                    <ui-button type="button" variant="quiet" size="compact" icon-only class="rule-response-expand" :aria-pressed="contentExpanded ? 'true' : 'false'" :title="contentExpanded ? t('modal.collapseContent') : t('modal.expandContent')" :aria-label="contentExpanded ? t('modal.collapseContent') : t('modal.expandContent')" @click="contentExpanded = !contentExpanded"><i class="bi" :class="contentExpanded ? 'bi-arrows-angle-contract' : 'bi-arrows-angle-expand'" aria-hidden="true"></i></ui-button></template>
                            </ui-code-viewer>
                        </div>
                    </div>
                    <div v-if="scenarioEnabled && form.scenarioName" class="form-block result-scenario-transition">
                        <div class="form-block-header">{{t('modal.scenarioTransition')}}</div>
                        <div class="scenario-transition-row">
                            <div class="scenario-transition-source">
                                <span>{{t('modal.scenarioName')}}</span>
                                <strong>{{form.scenarioName}}</strong>
                            </div>
                            <i class="bi bi-arrow-right" aria-hidden="true"></i>
                            <div class="form-group">
                                <label class="form-label" for="ruleNewScenarioState">{{t('modal.newState')}}</label>
                                <input id="ruleNewScenarioState" class="form-control" v-model.trim="form.newScenarioState" :placeholder="t('modal.scenarioStatePlaceholder')" maxlength="100">
                            </div>
                        </div>
                        <div class="sub-info scenario-transition-hint">{{t('modal.scenarioTransitionHint')}}</div>
                    </div>
                    </div>
                    <section v-if="responseDropdownOpen" id="ruleResponsePickerDrawer" class="response-picker-drawer" role="region" :aria-label="t('modal.responsePickerDrawerTitle')">
                        <header class="response-picker-drawer-header">
                            <div>
                                <h4>{{t('modal.responsePickerDrawerTitle')}}</h4>
                                <p>{{t('modal.responsePickerDrawerHint')}}</p>
                            </div>
                            <ui-button type="button" variant="secondary" size="compact" icon-only @click="closeResponsePicker" :aria-label="t('modal.closeResponsePicker')" :title="t('modal.closeResponsePicker')"><i class="bi bi-x-lg" aria-hidden="true"></i></ui-button>
                        </header>
                        <form class="response-picker-drawer-search" @submit.prevent="$emit('search-response-picker')">
                            <div class="response-picker-control is-open">
                                <i class="bi bi-search response-picker-search-icon" aria-hidden="true"></i>
                                <input id="ruleResponsePickerInput" ref="responsePickerInput" class="response-picker-input" role="combobox" aria-autocomplete="list" aria-controls="ruleResponsePickerList" aria-expanded="true" :aria-activedescendant="responsePickerActiveIndex >= 0 ? responseOptionId(filteredResponsePicker[responsePickerActiveIndex]) : undefined" :value="responsePickerSearch" @input="onResponseSearchInput" @keydown="onResponsePickerKeydown" :placeholder="t('modal.searchResponseByNameOrId')">
                                <button v-if="responsePickerSearch" type="button" class="response-picker-clear" @click="clearResponseSearch" :aria-label="t('modal.clearSearch')" :title="t('modal.clearSearch')"><i class="bi bi-x-lg" aria-hidden="true"></i></button>
                            </div>
                            <ui-button type="submit" variant="primary" class="response-picker-search-submit"><i class="bi bi-search" aria-hidden="true"></i>{{t('common.searchAction')}}</ui-button>
                        </form>
                        <div class="response-picker-drawer-toolbar">
                            <ui-choice-group class="response-picker-filters" option-class="response-picker-filter" variant="compact"
                                :model-value="responsePickerSseOnly" :options="responsePickerFilterOptions" :aria-label="t('modal.responseTypeFilter')"
                                @update:model-value="$emit('update:response-picker-sse-only',$event)"></ui-choice-group>
                        </div>
                        <!-- While the next page loads the current one stays in place (dimmed only if the wait is noticeable), so paging never blanks the list. -->
                        <div id="ruleResponsePickerList" ref="responsePickerResults" class="response-picker-drawer-results" :class="{'is-stale': responsePickerLoading && filteredResponsePicker.length}" role="listbox" :aria-label="t('modal.responsePickerResults')" :aria-busy="responsePickerLoading">
                            <div v-if="responsePickerLoading && !filteredResponsePicker.length" class="response-picker-state loading-reveal"><span class="spinner-sm" aria-hidden="true"></span>{{t('modal.loadingResponses')}}</div>
                            <div v-else-if="responsePickerError" class="response-picker-state is-error">
                                <span>{{t('modal.responsePickerLoadFailed')}}</span>
                                <ui-button type="button" variant="secondary" size="compact" @click="$emit('search-response-picker')">{{t('common.retry')}}</ui-button>
                            </div>
                            <button v-else v-for="(r,index) in filteredResponsePicker" :id="responseOptionId(r)" :key="r.id" type="button" role="option" :aria-selected="form.responseId===r.id" @mouseenter="responsePickerActiveIndex=index" @focus="responsePickerActiveIndex=index" @click="selectResponse(r)" class="response-picker-drawer-item" :class="{selected:form.responseId===r.id,active:responsePickerActiveIndex===index}">
                                <span class="response-dropdown-check" aria-hidden="true"><i class="bi" :class="form.responseId===r.id?'bi-check-circle-fill':'bi-circle'"></i></span>
                                <span class="response-picker-drawer-copy">
                                    <strong>{{r.description||t('responses.noDescription')}}</strong>
                                    <small><code>#{{r.id}}</code><span>{{r.contentType==='SSE' ? 'SSE' : t('modal.responseTypeGeneral')}}</span><span>{{fmtSize(r.bodySize||0)}}</span><span v-if="r.usageCount">{{t('modal.rulesUsing', {count: r.usageCount})}}</span><span v-if="r.updatedAt">{{fmtTime(r.updatedAt)}}</span></small>
                                </span>
                                <i class="bi bi-chevron-right" aria-hidden="true"></i>
                            </button>
                            <div v-if="!responsePickerLoading && !responsePickerError && !filteredResponsePicker.length" class="response-picker-state response-picker-empty-state">
                                <span>{{t('modal.noMatchingResponse')}}</span>
                                <div class="response-picker-empty-actions">
                                    <ui-button type="button" variant="primary" size="compact" @click="form.responseMode='new';closeResponsePicker();$emit('on-response-mode-change')"><i class="bi bi-file-earmark-plus" aria-hidden="true"></i>{{t('modal.createNewResponse')}}</ui-button>
                                    <ui-button type="button" variant="secondary" size="compact" @click="closeResponsePicker();$emit('go-to-responses','')"><i class="bi bi-box-arrow-up-right" aria-hidden="true"></i>{{t('modal.goToResponseManagement')}}</ui-button>
                                </div>
                            </div>
                        </div>
                        <footer class="response-picker-drawer-footer">
                            <span>{{t('modal.responsePickerPageStatus', {page:responsePickerPage + 1, total:responsePickerTotalPages || 1})}}</span>
                            <div>
                                <ui-button type="button" variant="secondary" size="compact" icon-only :disabled="responsePickerPage <= 0" @click="$emit('change-response-picker-page',responsePickerPage - 1)" :aria-label="t('modal.previousPage')" :title="t('modal.previousPage')"><i class="bi bi-chevron-left" aria-hidden="true"></i></ui-button>
                                <ui-button type="button" variant="secondary" size="compact" icon-only :disabled="responsePickerPage + 1 >= responsePickerTotalPages" @click="$emit('change-response-picker-page',responsePickerPage + 1)" :aria-label="t('modal.nextPage')" :title="t('modal.nextPage')"><i class="bi bi-chevron-right" aria-hidden="true"></i></ui-button>
                            </div>
                        </footer>
                    </section>
                </div>
            </div>
            <slot v-else name="declarative"></slot>
            <!-- Test column: below the two panes, normally collapsed -->
            <section v-if="editorMode==='form' && editing" class="rule-test-bar" :aria-label="t('modal.testRule')">
                    <div class="form-block rule-test-block">
                        <button type="button" class="form-block-header rule-test-toggle" :aria-expanded="testExpanded" aria-controls="ruleTestPanel" @click="$emit('update:test-expanded',!testExpanded)">
                            <i class="bi" :class="testExpanded?'bi-chevron-down':'bi-chevron-right'" aria-hidden="true"></i>
                            <span>{{t('modal.testRule')}}</span>
                        </button>
                        <div v-show="testExpanded" id="ruleTestPanel" class="rule-test-panel">
                            <div class="rule-test-target">
                                <div class="rule-test-target-primary">
                                    <template v-if="form.protocol==='HTTP'">
                                        <ui-badge class="badge badge-method" :data-method="form.method||'GET'">{{form.method||'GET'}}</ui-badge>
                                        <code>/mock{{ruleTestPath(form)}}</code>
                                    </template>
                                    <template v-else>
                                        <ui-badge class="badge badge-jms">JMS</ui-badge>
                                        <code>{{form.matchKey||'*'}}</code>
                                    </template>
                                </div>
                                <span v-if="form.targetHost" class="rule-test-host"><i class="bi bi-arrow-right" aria-hidden="true"></i>{{form.targetHost}}</span>
                                <span v-if="conditionTotal" class="rule-test-condition-count">{{t('modal.testConditionCount', {count:conditionTotal})}}</span>
                            </div>
                            <div class="rule-test-fields">
                                <template v-if="form.protocol==='HTTP'">
                                    <div class="form-group">
                                        <label class="form-label" for="testQuery">{{t('modal.testQuery')}}</label>
                                        <input id="testQuery" class="form-control form-control-sm" v-model="testParams.query" :placeholder="form.queryCondition||'key=value&...'">
                                    </div>
                                    <div class="form-group">
                                        <label class="form-label" for="testHeaders">{{t('modal.testHeaders')}}</label>
                                        <input id="testHeaders" class="form-control form-control-sm" v-model="testParams.headersStr" :placeholder="t('modal.testHeadersPlaceholder')">
                                    </div>
                                    <div class="form-group rule-test-wide">
                                        <label class="form-label" for="testBody">{{t('modal.testBody')}}</label>
                                        <textarea id="testBody" class="form-control form-control-sm rule-test-body" v-model="testParams.body" rows="6" :placeholder="form.bodyCondition||t('modal.testBodyPlaceholder')"></textarea>
                                    </div>
                                </template>
                                <template v-else>
                                    <div class="form-group rule-test-wide">
                                        <label class="form-label" for="testMessage">{{t('modal.testMessage')}}</label>
                                        <textarea id="testMessage" class="form-control form-control-sm rule-test-body" v-model="testParams.body" rows="6" :placeholder="form.bodyCondition||t('modal.testMessagePlaceholder')"></textarea>
                                    </div>
                                    <div class="form-group rule-test-timeout">
                                        <label class="form-label" for="testTimeout">{{t('modal.testTimeout')}}</label>
                                        <div class="input-affix"><input id="testTimeout" type="number" class="form-control form-control-sm" v-model.number="testParams.timeout" min="1"><span class="input-affix-postfix">{{t('modal.seconds')}}</span></div>
                                    </div>
                                </template>
                            </div>
                            <div class="rule-test-actions">
                                <ui-button type="button" variant="primary" size="compact" @click="$emit('run-test')" :disabled="testLoading">
                                    <i class="bi" :class="testLoading?'bi-arrow-clockwise spin':'bi-send'" aria-hidden="true"></i>{{t('modal.sendTest')}}
                                </ui-button>
                                <ui-button type="button" variant="secondary" size="compact" @click="$emit('generate-test-data')" :disabled="!conditions.length" :title="t('modal.generateTestData')">
                                    <i class="bi bi-magic" aria-hidden="true"></i>{{t('modal.generateTestData')}}
                                </ui-button>
                                <ui-button v-if="testLoading && testSseMode" type="button" variant="danger" size="compact" @click="$emit('stop-sse-test')">
                                    <i class="bi bi-stop-circle" aria-hidden="true"></i>{{t('modal.stop')}}
                                </ui-button>
                            </div>
                            <section v-if="testSseMode && testSseEvents.length" class="rule-test-output" aria-live="polite">
                                <div class="rule-test-output-header">
                                    <span><i class="bi bi-broadcast" aria-hidden="true"></i>{{t('modal.sseEvents')}}</span>
                                    <span class="rule-test-output-meta">{{t('modal.sseEventCount', {count:testSseEvents.length})}}</span>
                                </div>
                                <ol class="rule-test-sse-list">
                                    <li v-for="(ev, i) in testSseEvents" :key="i" class="rule-test-sse-event">
                                        <div class="rule-test-sse-meta"><span>{{t('modal.ssePreviewEventIndex', {index:i+1})}}</span><span>{{ev.time}} ms</span><code v-if="ev.event">event: {{ev.event}}</code><code v-if="ev.id">id: {{ev.id}}</code></div>
                                        <pre>{{ev.data}}</pre>
                                    </li>
                                </ol>
                            </section>
                            <section v-if="!testSseMode && testResult" class="rule-test-output" :class="{'is-error':testResult.status>=400}" aria-live="polite">
                                <div class="rule-test-output-header">
                                    <span><i class="bi" :class="testResult.status<400?'bi-terminal':'bi-exclamation-triangle'" aria-hidden="true"></i>{{testResult.status<400?t('modal.testResult'):t('modal.error')}}</span>
                                    <span class="rule-test-output-meta tabular-nums">{{testResult.status}} · {{testResult.elapsed}} ms</span>
                                </div>
                                <pre class="test-result">{{testResult.body}}</pre>
                            </section>
                            <section v-if="testSseMode && testResult" class="rule-test-output is-error" aria-live="assertive">
                                <div class="rule-test-output-header"><span><i class="bi bi-exclamation-triangle" aria-hidden="true"></i>{{t('modal.error')}}</span><span class="rule-test-output-meta">{{testResult.status}}</span></div>
                                <pre class="test-result">{{testResult.body}}</pre>
                            </section>
                        </div>
                    </div>
            </section>

            <div v-if="editorMode==='form' && showCatchAllWarning" class="catch-all-warning">
                <i class="bi bi-exclamation-triangle-fill"></i>
                <span>{{t('modal.catchAllWarning')}}</span>
                <label class="catch-all-confirm-label">
                    <input type="checkbox" :checked="catchAllConfirmed" @change="$emit('update:catch-all-confirmed', $event.target.checked)">
                    {{t('modal.catchAllConfirm')}}
                </label>
            </div>
            <div v-if="editorMode==='form'" class="modal-footer" data-tour="save">
                <span v-if="!canSave" class="sub-info modal-footer-status"><i class="bi bi-info-circle"></i> {{t('modal.requiredFieldsHint')}}</span>
                <span v-else class="modal-footer-hint"><kbd>{{saveShortcutKey}}</kbd><kbd>Enter</kbd>{{t('modal.saveAndCloseShortcut')}}</span>
                <ui-button variant="quiet" :disabled="saving" @click="$emit('close')">{{t('modal.cancel')}}</ui-button>
                <ui-button variant="secondary" @click="requestSave(false)" :disabled="(!canSave && !sseBulkPending)||saving"><ui-motion-icon :icon="saving?'bi-arrow-clockwise':'bi-floppy'" :spin="saving"></ui-motion-icon> {{t('modal.save')}}</ui-button>
                <ui-button variant="primary" @click="requestSave(true)" :disabled="(!canSave && !sseBulkPending)||saving"><ui-motion-icon :icon="saving?'bi-arrow-clockwise':'bi-check2-circle'" :spin="saving"></ui-motion-icon> {{t('modal.saveAndClose')}}</ui-button>
            </div>
        </div>
    </div>
    </ui-modal-transition>
    `
};
