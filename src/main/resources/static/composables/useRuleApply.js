/**
 * useRuleApply - Declarative rule setting process and form draft conversion.
 */
const useRuleApply = ({ showToast, showConfirm, t, requireLogin, login, loadRules, markRulesDirty, scenariosEnabled }) => {
    const ruleApplyText = Vue.ref('');
    const ruleApplyLoading = Vue.ref(false);
    const ruleApplySaving = Vue.ref(false);
    const ruleApplyError = Vue.ref('');
    const ruleApplyOperation = Vue.ref('');
    const ruleApplySchema = Vue.ref(null);
    const ruleApplySchemaError = Vue.ref('');
    const ruleApplyIdentity = Vue.ref(null);
    const ruleApplyValidationVisible = Vue.ref(false);
    // When the file has spec.match (structural condition), it is echo.mock/v2, otherwise it remains v1; it is determined by the content and does not need to be modified by the user.
    const API_V1 = 'echo.mock/v1';
    const API_V2 = 'echo.mock/v2';
    const ruleApplyApiVersion = Vue.ref(API_V1);
    const apiVersionFor = document => (document?.spec && typeof document.spec === 'object'
        && document.spec.match != null ? API_V2 : API_V1);

    const templates = {
        HTTP_MOCK: {
            apiVersion: 'echo.mock/v1',
            kind: 'Rule',
            metadata: {},
            spec: {
                protocol: 'HTTP',
                method: 'GET',
                matchKey: '/api/example',
                action: 'MOCK',
                status: 200,
                responseHeaders: { 'Content-Type': 'application/json' },
                responseBody: { message: 'ok' },
                delayMs: 0,
                priority: 0,
                enabled: true,
                protected: false,
                tags: {}
            }
        },
        HTTP_FORWARD: {
            apiVersion: 'echo.mock/v1',
            kind: 'Rule',
            metadata: {},
            spec: {
                protocol: 'HTTP',
                method: 'GET',
                matchKey: '/api/example',
                action: 'FORWARD',
                forwardTargetMode: 'ORIGINAL_HOST',
                delayMs: 0,
                priority: 0,
                enabled: true,
                protected: false,
                tags: {}
            }
        },
        HTTP_FAULT: {
            apiVersion: 'echo.mock/v1',
            kind: 'Rule',
            metadata: {},
            spec: {
                protocol: 'HTTP',
                method: 'GET',
                matchKey: '/api/example',
                action: 'MOCK',
                faultType: 'CONNECTION_RESET',
                delayMs: 0,
                priority: 0,
                enabled: true,
                protected: false,
                tags: {}
            }
        },
        JMS: {
            apiVersion: 'echo.mock/v1',
            kind: 'Rule',
            metadata: {},
            spec: {
                protocol: 'JMS',
                matchKey: 'ORDER.REQUEST.Q',
                responseBody: { status: 'accepted' },
                delayMs: 0,
                priority: 0,
                enabled: true,
                protected: false,
                tags: {}
            }
        }
    };

    const templateText = template => JSON.stringify(templates[template] || templates.HTTP_MOCK, null, 2);

    const ruleApplySystemFields = Vue.computed(() => ({
        apiVersion: ruleApplyApiVersion.value,
        kind: ruleApplySchema.value?.kind || 'Rule',
        id: ruleApplyIdentity.value?.id || null,
        resourceVersion: ruleApplyIdentity.value?.version ?? null
    }));

    const identityFromDocument = document => document?.metadata?.id ? {
        id: document.metadata.id,
        version: document.metadata.resourceVersion,
        protocol: document.spec?.protocol
    } : null;

    const enforceSystemFields = text => {
        let document;
        try { document = JSON.parse(text); }
        catch { return { text, changed: false }; }
        if (!document || typeof document !== 'object' || Array.isArray(document)) {
            return { text, changed: false };
        }

        let changed = false;
        const setValue = (target, key, value) => {
            if (target[key] !== value) {
                target[key] = value;
                changed = true;
            }
        };
        ruleApplyApiVersion.value = apiVersionFor(document);
        setValue(document, 'apiVersion', ruleApplyApiVersion.value);
        setValue(document, 'kind', ruleApplySystemFields.value.kind);
        if (!document.metadata || typeof document.metadata !== 'object' || Array.isArray(document.metadata)) {
            document.metadata = {};
            changed = true;
        }
        if (ruleApplyIdentity.value) {
            setValue(document.metadata, 'id', ruleApplyIdentity.value.id);
            setValue(document.metadata, 'resourceVersion', ruleApplyIdentity.value.version);
        } else {
            for (const key of ['id', 'resourceVersion']) {
                if (Object.prototype.hasOwnProperty.call(document.metadata, key)) {
                    delete document.metadata[key];
                    changed = true;
                }
            }
        }
        return {
            text: changed ? JSON.stringify(document, null, 2) : text,
            changed
        };
    };

    const parseJsonObject = value => {
        if (value && typeof value === 'object' && !Array.isArray(value)) { return value; }
        if (!value || typeof value !== 'string') { return {}; }
        try {
            const parsed = JSON.parse(value);
            return parsed && typeof parsed === 'object' && !Array.isArray(parsed) ? parsed : {};
        } catch { return {}; }
    };

    const parseResponseBody = value => {
        if (value == null || typeof value !== 'string') { return value; }
        const trimmed = value.trim();
        if (!trimmed.startsWith('{') && !trimmed.startsWith('[')) { return value; }
        try { return JSON.parse(value); } catch { return value; }
    };

    const stringifyResponseBody = value => {
        if (value == null) { return ''; }
        return typeof value === 'string' ? value : JSON.stringify(value, null, 2);
    };

    const normalizeResponseBody = value => {
        const parsed = parseResponseBody(value);
        return typeof parsed === 'string' ? parsed : JSON.stringify(parsed);
    };

    const serializeConditions = (conditions, type) => conditions
        .filter(condition => condition.type === type && condition.field && condition.value)
        .map(condition => condition.field + (condition.operator || '=') + condition.value)
        .join(';') || null;

    /** The old condition of the file is converted into a condition column (the disassembly rules are the same as the backend); when it cannot be fully expressed, null is returned, and the old format fragment of the advanced mode is displayed instead. */
    const deserializeConditions = spec => MatchTree.toSimpleRows(spec.bodyCondition, spec.queryCondition, spec.headerCondition);

    /** Advanced conditions consisting only of old format fragments write back the three old fields (the same as when saving in the backend), and the file remains v1. */
    const legacyStringsOf = matchSpec => {
        try { return MatchTree.toLegacyStrings(MatchTree.fromSpec(matchSpec)); } catch { return null; }
    };

    const createDocumentFromForm = ({ form, conditions, editing, responseBody, matchSpec = null }) => {
        const http = form.protocol === 'HTTP';
        const faulting = form.faultType && form.faultType !== 'NONE';
        const action = faulting ? 'MOCK' : (form.action || 'MOCK');
        const forwarding = !faulting && action === 'FORWARD';
        const usesExistingResponse = !forwarding && !faulting && form.responseMode === 'existing' && form.responseId;
        const metadataId = form.id || editing?.id;
        const metadataVersion = form.version ?? editing?.version;
        const spec = {
            protocol: form.protocol,
            targetHost: http ? (form.targetHost || null) : null,
            matchKey: form.matchKey,
            pathTemplate: http && hasPathVariables(form.matchKey) ? form.pathTemplate !== false : null,
            method: http ? form.method : null,
            bodyCondition: serializeConditions(conditions, 'body'),
            queryCondition: http ? serializeConditions(conditions, 'query') : null,
            headerCondition: http ? serializeConditions(conditions, 'header') : null,
            priority: Number(form.priority) || 0,
            description: form.description || null,
            enabled: form.enabled !== false,
            protected: form.isProtected === true,
            tags: parseJsonObject(form.tags),
            responseId: usesExistingResponse ? Number(form.responseId) : null,
            responseBody: forwarding || faulting ? null : parseResponseBody(responseBody),
            responseDescription: forwarding || faulting ? null : (form.responseDescription || null),
            status: http && !forwarding ? Number(form.status || 200) : null,
            responseHeaders: http && !forwarding && !faulting ? parseJsonObject(form.responseHeaders) : null,
            delayMs: Number(form.delayMs) || 0,
            maxDelayMs: form.maxDelayMs == null || form.maxDelayMs === '' ? null : Number(form.maxDelayMs),
            sseEnabled: http && !forwarding && !faulting ? form.sseEnabled === true : null,
            sseLoopEnabled: http && !forwarding && !faulting ? form.sseLoopEnabled === true : null,
            responseContentType: http && !forwarding && !faulting ? (form.responseContentType || null) : null,
            action,
            forwardTargetMode: forwarding ? (form.forwardTargetMode
                || (http ? 'ORIGINAL_HOST' : 'DEFAULT_CONNECTION')) : null,
            httpTargetConnectionId: http && forwarding && form.forwardTargetMode === 'CONNECTION'
                ? Number(form.httpTargetConnectionId) : null,
            forwardOriginalHost: http && forwarding && (form.forwardTargetMode || 'ORIGINAL_HOST') === 'ORIGINAL_HOST'
                ? (form.forwardOriginalHost || null) : null,
            forwardOverrides: http && forwarding && form.forwardOverrides && Object.keys(form.forwardOverrides).length > 0
                ? form.forwardOverrides : null,
            jmsTargetConnectionId: !http && forwarding && form.forwardTargetMode === 'CONNECTION'
                ? form.jmsTargetConnectionId : null,
            faultType: form.faultType || 'NONE',
            scenarioName: form.scenarioName || null,
            requiredScenarioState: form.scenarioName ? (form.requiredScenarioState || null) : null,
            newScenarioState: form.scenarioName ? (form.newScenarioState || null) : null
        };
        Object.keys(spec).forEach(key => {
            if (spec[key] == null) { delete spec[key]; }
        });
        if (spec.tags && Object.keys(spec.tags).length === 0) { delete spec.tags; }
        if (spec.responseHeaders && Object.keys(spec.responseHeaders).length === 0) { delete spec.responseHeaders; }
        const legacyStrings = matchSpec ? legacyStringsOf(matchSpec) : null;
        if (legacyStrings) {
            ['bodyCondition', 'queryCondition', 'headerCondition'].forEach(key => {
                if (legacyStrings[key] && (http || key === 'bodyCondition')) { spec[key] = legacyStrings[key]; } else { delete spec[key]; }
            });
        } else if (matchSpec) {
            // Structured conditions replace three legacy condition fields (both are mutually exclusive)
            delete spec.bodyCondition;
            delete spec.queryCondition;
            delete spec.headerCondition;
            spec.match = matchSpec;
        }
        return {
            apiVersion: spec.match ? API_V2 : API_V1,
            kind: 'Rule',
            metadata: metadataId ? { id: metadataId, resourceVersion: metadataVersion } : {},
            spec
        };
    };

    const createFormDraftFromDocument = (document, { currentForm = {}, existingResponseBody = '', existingResponseLoaded = false } = {}) => {
        if (!document || ![API_V1, API_V2].includes(document.apiVersion) || document.kind !== 'Rule' || !document.spec) {
            throw new Error('INVALID_RULE_DOCUMENT');
        }
        const spec = document.spec;
        const documentBody = stringifyResponseBody(spec.responseBody);
        const canKeepExistingResponse = Boolean(spec.responseId) && (
            spec.responseBody == null
            || (existingResponseLoaded
                && normalizeResponseBody(documentBody) === normalizeResponseBody(existingResponseBody))
        );
        const responseMode = canKeepExistingResponse ? 'existing' : 'new';
        return {
            form: {
                ...currentForm,
                id: document.metadata?.id,
                version: document.metadata?.resourceVersion,
                protocol: spec.protocol || 'HTTP',
                targetHost: spec.targetHost || '',
                matchKey: spec.matchKey || '',
                pathTemplate: spec.pathTemplate ?? null,
                method: spec.method || 'GET',
                priority: spec.priority ?? 0,
                description: spec.description || '',
                enabled: spec.enabled !== false,
                isProtected: spec.protected === true,
                tags: spec.tags && Object.keys(spec.tags).length ? JSON.stringify(spec.tags) : '',
                responseId: responseMode === 'existing' ? spec.responseId : null,
                responseBody: documentBody,
                responseDescription: spec.responseDescription || '',
                responseMode,
                status: spec.status ?? 200,
                responseHeaders: spec.responseHeaders && Object.keys(spec.responseHeaders).length
                    ? JSON.stringify(spec.responseHeaders) : '',
                delayMs: spec.delayMs ?? 0,
                maxDelayMs: spec.maxDelayMs ?? null,
                sseEnabled: spec.sseEnabled === true,
                sseLoopEnabled: spec.sseLoopEnabled === true,
                responseContentType: spec.responseContentType || null,
                action: spec.action || 'MOCK',
                forwardTargetMode: spec.forwardTargetMode
                    || (spec.protocol === 'JMS' ? 'DEFAULT_CONNECTION' : 'ORIGINAL_HOST'),
                httpTargetConnectionId: spec.httpTargetConnectionId ?? null,
                forwardOriginalHost: spec.forwardOriginalHost || '',
                forwardOverrides: spec.forwardOverrides && typeof spec.forwardOverrides === 'object'
                    ? JSON.parse(JSON.stringify(spec.forwardOverrides)) : null,
                jmsTargetConnectionId: spec.jmsTargetConnectionId ?? null,
                faultType: spec.faultType || 'NONE',
                scenarioName: spec.scenarioName || '',
                requiredScenarioState: spec.requiredScenarioState || '',
                newScenarioState: spec.newScenarioState || '',
                bodyCondition: spec.bodyCondition || '',
                queryCondition: spec.queryCondition || '',
                headerCondition: spec.headerCondition || ''
            },
            conditions: deserializeConditions(spec) || [],
            matchSpec: spec.match && typeof spec.match === 'object' ? spec.match
                : (deserializeConditions(spec) ? null : MatchTree.toSpec(MatchTree.fromLegacyStrings(
                    spec.bodyCondition, spec.queryCondition, spec.headerCondition), true)),
            sseEvents: spec.sseEnabled && documentBody
                ? deserializeSseEvents(documentBody)
                : [{ event: '', data: '', id: '', delayMs: 0, type: 'normal' }],
            identity: document.metadata?.id ? {
                id: document.metadata.id,
                version: document.metadata.resourceVersion,
                protocol: spec.protocol
            } : null
        };
    };

    const getPathValue = (document, path) => path.split('.').reduce(
        (value, part) => value == null ? undefined : value[part], document);

    const hasPath = (document, path) => {
        const parts = path.split('.');
        let value = document;
        for (const part of parts) {
            if (!value || typeof value !== 'object' || !Object.prototype.hasOwnProperty.call(value, part)) {
                return false;
            }
            value = value[part];
        }
        return true;
    };

    const lineForPath = (text, path) => {
        const key = path.split('.').pop();
        const escaped = key.replace(/[.*+?^${}()|[\]\\]/g, '\\$&');
        const match = new RegExp('"' + escaped + '"\\s*:').exec(text);
        return match ? text.slice(0, match.index).split('\n').length : null;
    };

    const validationMessage = error => {
        const params = { path: error.path, ...error.details };
        if (Array.isArray(params.allowedValues)) { params.values = params.allowedValues.join(', '); }
        const keys = {
            JSON_SYNTAX: 'rules.applyValidationJsonSyntax',
            DOCUMENT_TYPE: 'rules.applyValidationDocumentType',
            REQUIRED: 'rules.applyValidationRequired',
            CONST: 'rules.applyValidationConst',
            UNKNOWN_FIELD: 'rules.applyValidationUnknown',
            TYPE: 'rules.applyValidationType',
            ALLOWED_VALUES: 'rules.applyValidationAllowed',
            MINIMUM: 'rules.applyValidationMinimum',
            RANGE: 'rules.applyValidationRangeGeneric',
            MAX_LENGTH: 'rules.applyValidationMaxLength',
            NOT_APPLICABLE: 'rules.applyValidationNotApplicable',
            DELAY_RANGE: 'rules.applyValidationDelayRange',
            HTTP_MATCH_KEY: 'rules.applyValidationHttpMatchKey',
            CONDITION_FORMAT: 'rules.applyValidationConditionFormat',
            INVALID_REGEX: 'rules.applyValidationRegex',
            SSE_LOOP_REQUIRES_SSE: 'rules.applyValidationSseLoop',
            CONTENT_TYPE_MISMATCH: 'rules.applyValidationContentType',
            SCENARIO_NAME_REQUIRED: 'rules.applyValidationScenarioName',
            FAULT_ACTION_CONFLICT: 'rules.applyValidationFaultAction',
            MAP_STRING_VALUE: 'rules.applyValidationStringMap',
            HEADER_NAME: 'rules.applyValidationHeaderName',
            HEADER_VALUE: 'rules.applyValidationHeaderValue',
            LINE_BREAK: 'rules.applyValidationLineBreak',
            UUID: 'rules.applyIdUuid',
            VERSION_REQUIRES_ID: 'rules.applyVersionRequiresId',
            SYSTEM_FIELD_READ_ONLY: 'rules.applyValidationSystemFieldReadOnly',
            SYSTEM_FIELD_REQUIRED: 'rules.applyValidationSystemFieldRequired',
            RESOURCE_ID_MISMATCH: 'rules.applyValidationResourceIdMismatch',
            MATCH_CONFLICT: 'rules.applyValidationMatchConflict',
            INVALID_MATCH: 'rules.applyValidationMatch'
        };
        return t(keys[error.code] || 'rules.applyValidationFailed', params);
    };

    const issue = (errors, code, path, details = {}) => {
        errors.push({
            code,
            path,
            details,
            line: lineForPath(ruleApplyText.value, path),
            message: validationMessage({ code, path, details })
        });
    };

    const validateUnknownFields = (errors, document) => {
        const specFields = new Set((ruleApplySchema.value?.fields || [])
            .filter(field => field.path.startsWith('spec.'))
            .map(field => field.path.substring(5)));
        // When the feature is turned off, existing Scenario rules can be saved as is; any status field changes will be rejected by the server.
        if (!scenariosEnabled?.value && document.metadata?.id) {
            ['scenarioName', 'requiredScenarioState', 'newScenarioState'].forEach(field => specFields.add(field));
        }
        const allowed = {
            document: new Set(['apiVersion', 'kind', 'metadata', 'spec']),
            metadata: new Set(['id', 'resourceVersion']),
            spec: specFields
        };
        const inspect = (value, path, keys) => {
            if (!value || typeof value !== 'object' || Array.isArray(value)) { return; }
            Object.keys(value).filter(key => !keys.has(key)).forEach(key => {
                issue(errors, 'UNKNOWN_FIELD', path === 'document' ? key : path + '.' + key, { field: key });
            });
        };
        inspect(document, 'document', allowed.document);
        inspect(document.metadata, 'metadata', allowed.metadata);
        inspect(document.spec, 'spec', allowed.spec);
    };

    const validateConditionValue = (errors, path, value) => {
        if (typeof value !== 'string' || !value.trim()) { return; }
        for (const raw of value.split(';')) {
            // Same disassembly rules as backend (first =), for example a=x!=y is field a, value x!=y
            const parsed = MatchTree.parseLegacyCondition(raw.trim());
            if (!parsed || !parsed.field || !parsed.value) {
                issue(errors, 'CONDITION_FORMAT', path);
                return;
            }
            if (parsed.operator === '~=') {
                try { new RegExp(parsed.value); }
                catch {
                    issue(errors, 'INVALID_REGEX', path);
                    return;
                }
            }
        }
    };

    const validateParsedDocument = document => {
        const errors = [];
        if (!document || typeof document !== 'object' || Array.isArray(document)) {
            issue(errors, 'DOCUMENT_TYPE', '$');
            return errors;
        }
        if (document.metadata != null && (typeof document.metadata !== 'object' || Array.isArray(document.metadata))) {
            issue(errors, 'TYPE', 'metadata', { type: t('rules.applyTypeObject') });
        }
        if (!document.spec || typeof document.spec !== 'object' || Array.isArray(document.spec)) {
            issue(errors, 'REQUIRED', 'spec');
            validateUnknownFields(errors, document);
            return errors;
        }

        validateUnknownFields(errors, document);
        if (document.apiVersion !== apiVersionFor(document)) {
            issue(errors, 'SYSTEM_FIELD_READ_ONLY', 'apiVersion');
        }
        if (document.kind !== ruleApplySystemFields.value.kind) {
            issue(errors, 'SYSTEM_FIELD_READ_ONLY', 'kind');
        }
        if (ruleApplyIdentity.value) {
            if (document.metadata?.id !== ruleApplyIdentity.value.id) {
                issue(errors, 'RESOURCE_ID_MISMATCH', 'metadata.id', { expected: ruleApplyIdentity.value.id });
            }
            if (document.metadata?.resourceVersion !== ruleApplyIdentity.value.version) {
                issue(errors, 'SYSTEM_FIELD_READ_ONLY', 'metadata.resourceVersion');
            }
        } else {
            if (document.metadata?.id != null) {
                issue(errors, 'SYSTEM_FIELD_READ_ONLY', 'metadata.id');
            }
            if (document.metadata?.resourceVersion != null) {
                issue(errors, 'SYSTEM_FIELD_READ_ONLY', 'metadata.resourceVersion');
            }
        }
        const protocol = document.spec.protocol;
        const action = document.spec.action || 'MOCK';
        const faulting = document.spec.faultType && document.spec.faultType !== 'NONE';
        const faultExcludedFields = new Set([
            'spec.responseId', 'spec.responseBody', 'spec.responseDescription',
            'spec.responseHeaders', 'spec.sseEnabled', 'spec.sseLoopEnabled',
            'spec.responseContentType', 'spec.forwardTargetMode', 'spec.httpTargetConnectionId',
            'spec.jmsTargetConnectionId', 'spec.forwardOriginalHost', 'spec.forwardOverrides'
        ]);
        const fields = ruleApplySchema.value?.fields || [];
        for (const field of fields) {
            const present = hasPath(document, field.path);
            const value = getPathValue(document, field.path);
            const protocolApplies = !field.protocols?.length || field.protocols.includes(protocol);
            const actionApplies = !field.actions?.length || field.actions.includes(action);
            const applicable = protocolApplies && actionApplies
                && (field.path !== 'spec.forwardOriginalHost'
                    || (document.spec.forwardTargetMode || 'ORIGINAL_HOST') === 'ORIGINAL_HOST')
                && !(faulting && faultExcludedFields.has(field.path));
            const required = applicable && !(faulting
                && document.spec.faultType === 'CONNECTION_RESET'
                && field.path === 'spec.status') && (field.requiredWhen === 'ALWAYS'
                || (field.requiredWhen === 'HTTP' && protocol === 'HTTP')
                || (field.requiredWhen === 'HTTP_FORWARD_CONNECTION'
                    && protocol === 'HTTP' && action === 'FORWARD'
                    && document.spec.forwardTargetMode === 'CONNECTION')
                || (field.requiredWhen === 'JMS_FORWARD_CONNECTION'
                    && protocol === 'JMS' && action === 'FORWARD'
                    && document.spec.forwardTargetMode === 'CONNECTION'));

            if (present && !applicable) {
                issue(errors, 'NOT_APPLICABLE', field.path, { context: protocol + (action ? ' / ' + action : '') });
                continue;
            }
            if (required && (!present || value == null || (typeof value === 'string' && !value.trim()))) {
                issue(errors, 'REQUIRED', field.path);
                continue;
            }
            if (!present || value == null || !applicable) { continue; }

            const typeMatches = field.type === 'any'
                || (field.type === 'string' && typeof value === 'string')
                || (field.type === 'integer' && Number.isInteger(value))
                || (field.type === 'boolean' && typeof value === 'boolean')
                || (field.type === 'object' && typeof value === 'object' && !Array.isArray(value));
            if (!typeMatches) {
                issue(errors, 'TYPE', field.path, { type: t('rules.applyType' + field.type.charAt(0).toUpperCase() + field.type.slice(1)) });
                continue;
            }
            // apiVersion is checked above: the schema lists only v2, but a rule without spec.match is a v1 document.
            if (field.path !== 'apiVersion'
                && field.allowedValues?.length && !field.allowedValues.includes(value)) {
                issue(errors, 'ALLOWED_VALUES', field.path, { allowedValues: field.allowedValues });
            }
            if (field.minimum != null && value < field.minimum) {
                issue(errors, 'MINIMUM', field.path, { minimum: field.minimum });
            }
            if (field.maximum != null && value > field.maximum) {
                issue(errors, 'RANGE', field.path, { minimum: field.minimum, maximum: field.maximum });
            }
            if (field.maxLength != null && typeof value === 'string' && value.length > field.maxLength) {
                issue(errors, 'MAX_LENGTH', field.path, { maximum: field.maxLength });
            }
            if (field.valueType === 'string' && typeof value === 'object' && !Array.isArray(value)) {
                if (Object.entries(value).some(([key, mapValue]) => !key.trim() || typeof mapValue !== 'string')) {
                    issue(errors, 'MAP_STRING_VALUE', field.path);
                }
            }
        }

        const spec = document.spec;
        if (typeof spec.maxDelayMs === 'number' && typeof spec.delayMs === 'number' && spec.maxDelayMs < spec.delayMs) {
            issue(errors, 'DELAY_RANGE', 'spec.maxDelayMs');
        }
        if (spec.sseLoopEnabled === true && spec.sseEnabled !== true) {
            issue(errors, 'SSE_LOOP_REQUIRES_SSE', 'spec.sseLoopEnabled');
        }
        if ((spec.requiredScenarioState || spec.newScenarioState) && !spec.scenarioName) {
            issue(errors, 'SCENARIO_NAME_REQUIRED', 'spec.scenarioName');
        }
        if (faulting && protocol === 'HTTP' && action === 'FORWARD') {
            issue(errors, 'FAULT_ACTION_CONFLICT', 'spec.action');
        }
        if (spec.responseContentType && protocol === 'HTTP' && action === 'MOCK') {
            const expected = spec.sseEnabled === true ? 'SSE_EVENTS' : 'TEXT';
            if (spec.responseContentType !== expected) {
                issue(errors, 'CONTENT_TYPE_MISMATCH', 'spec.responseContentType', { expected });
            }
        }
        if (protocol === 'HTTP' && typeof spec.matchKey === 'string' && spec.matchKey.trim()
            && spec.matchKey !== '*' && !spec.matchKey.startsWith('/')) {
            issue(errors, 'HTTP_MATCH_KEY', 'spec.matchKey');
        }
        ['bodyCondition', 'queryCondition', 'headerCondition'].forEach(name => {
            validateConditionValue(errors, 'spec.' + name, spec[name]);
        });
        if (spec.match != null && ['bodyCondition', 'queryCondition', 'headerCondition'].some(name => spec[name])) {
            issue(errors, 'MATCH_CONFLICT', 'spec.match');
        }
        if (spec.targetHost && /[\r\n]/.test(spec.targetHost)) {
            issue(errors, 'LINE_BREAK', 'spec.targetHost');
        }
        if (spec.responseHeaders && typeof spec.responseHeaders === 'object' && !Array.isArray(spec.responseHeaders)) {
            const headerName = /^[!#$%&'*+.^_`|~0-9A-Za-z-]+$/;
            for (const [name, value] of Object.entries(spec.responseHeaders)) {
                if (!headerName.test(name)) { issue(errors, 'HEADER_NAME', 'spec.responseHeaders.' + name); }
                if (typeof value === 'string' && /[\r\n]/.test(value)) {
                    issue(errors, 'HEADER_VALUE', 'spec.responseHeaders.' + name);
                }
            }
        }
        if (document.metadata?.id) {
            const uuid = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i;
            if (!uuid.test(document.metadata.id)) { issue(errors, 'UUID', 'metadata.id'); }
        } else if (document.metadata?.resourceVersion != null) {
            issue(errors, 'VERSION_REQUIRES_ID', 'metadata.resourceVersion');
        }
        return errors;
    };

    const ruleApplyValidationErrors = Vue.computed(() => {
        if (!ruleApplyText.value.trim()) {
            return [{ code: 'REQUIRED', path: '$', line: null, details: {}, message: t('rules.applyDocumentRequired') }];
        }
        try {
            return validateParsedDocument(JSON.parse(ruleApplyText.value));
        } catch (error) {
            const position = Number(error.message?.match(/position\s+(\d+)/i)?.[1]);
            const line = Number.isFinite(position)
                ? ruleApplyText.value.slice(0, position).split('\n').length
                : null;
            return [{ code: 'JSON_SYNTAX', path: '$', line, details: {}, message: t('rules.applyValidationJsonSyntax') }];
        }
    });

    const loadRuleApplySchema = async () => {
        if (ruleApplySchema.value) { return true; }
        ruleApplyLoading.value = true;
        ruleApplySchemaError.value = '';
        const response = await apiCall('/api/admin/rules/schema?apiVersion=' + encodeURIComponent(API_V2), {}, { silent: true });
        ruleApplyLoading.value = false;
        if (!response?.ok) {
            ruleApplySchemaError.value = t('rules.applySchemaLoadFailed');
            ruleApplyError.value = ruleApplySchemaError.value;
            return false;
        }
        ruleApplySchema.value = await response.json();
        return true;
    };

    const setRuleApplyDocument = document => {
        let parsed = document;
        if (typeof document === 'string') {
            try { parsed = JSON.parse(document); } catch { parsed = null; }
        }
        ruleApplyIdentity.value = identityFromDocument(parsed);
        const text = typeof document === 'string' ? document : JSON.stringify(document, null, 2);
        ruleApplyText.value = enforceSystemFields(text).text;
        ruleApplyError.value = '';
        ruleApplyOperation.value = '';
        ruleApplyValidationVisible.value = false;
    };

    const updateRuleApplyText = value => {
        const enforced = enforceSystemFields(value);
        ruleApplyText.value = enforced.text;
        ruleApplyError.value = enforced.changed ? t('rules.applySystemFieldsRestored') : '';
        ruleApplyOperation.value = '';
        ruleApplyValidationVisible.value = true;
    };

    const readRuleApplyDocument = ({ validate = true } = {}) => {
        try {
            const parsed = JSON.parse(ruleApplyText.value);
            const firstError = validate ? ruleApplyValidationErrors.value[0] : null;
            if (firstError) {
                ruleApplyError.value = firstError.message;
                return null;
            }
            return parsed;
        }
        catch {
            ruleApplyError.value = t('rules.applyInvalidJson');
            return null;
        }
    };

    const localizeValidationError = body => {
        if (body?.validationCode) {
            return validationMessage({
                code: body.validationCode,
                path: body.path || '$',
                details: body
            });
        }
        const message = body?.error;
        const exactMessages = {
            'Apply document is required': 'rules.applyDocumentRequired',
            'spec is required': 'rules.applySpecRequired',
            'spec.protocol is required': 'rules.applyProtocolRequired',
            'spec.matchKey is required': 'rules.applyMatchKeyRequired',
            'spec.method is required for HTTP rules': 'rules.applyMethodRequired',
            'spec.status must be between 100 and 599': 'rules.applyStatusRange',
            'spec.delayMs must be zero or greater': 'rules.applyDelayNonNegative',
            'spec.maxDelayMs must be zero or greater': 'rules.applyMaxDelayNonNegative',
            'spec.maxDelayMs must be greater than or equal to spec.delayMs': 'rules.applyDelayRange',
            'spec.responseId must be greater than zero': 'rules.applyResponseIdPositive',
            'metadata.id must be a UUID': 'rules.applyIdUuid',
            'metadata.resourceVersion requires metadata.id': 'rules.applyVersionRequiresId',
            'metadata.resourceVersion must be zero or greater': 'rules.applyVersionNonNegative',
            'metadata.resourceVersion is required when updating an existing rule': 'rules.applyVersionRequired'
        };
        if (exactMessages[message]) { return t(exactMessages[message]); }

        const unknownField = message?.match(/^Unknown (document|metadata|spec) field: (.+)$/);
        if (unknownField) {
            return t('rules.applyUnknownField', { path: unknownField[1], field: unknownField[2] });
        }
        if (message?.startsWith('apiVersion must be ')) {
            return t('rules.applyApiVersion', { value: message.slice('apiVersion must be '.length) });
        }
        if (message?.startsWith('kind must be ')) {
            return t('rules.applyKind', { value: message.slice('kind must be '.length) });
        }
        const disabledProtocol = message?.match(/^(HTTP|JMS) is not enabled$/);
        if (disabledProtocol) {
            return t('rules.applyProtocolDisabled', { protocol: disabledProtocol[1] });
        }
        return t('rules.applyValidationFailed');
    };

    const resetRuleApply = () => {
        if (ruleApplySaving.value) { return; }
        ruleApplyText.value = '';
        ruleApplyError.value = '';
        ruleApplyOperation.value = '';
        ruleApplyIdentity.value = null;
        ruleApplyValidationVisible.value = false;
    };

    const replaceRuleApplyTemplate = async template => {
        let hasIdentity = false;
        try { hasIdentity = !!JSON.parse(ruleApplyText.value || '{}')?.metadata?.id; } catch { /* invalid JSON can be replaced */ }
        if (hasIdentity) {
            const confirmed = await showConfirm({
                title: t('rules.applyReplaceTitle'),
                message: t('rules.applyReplaceMessage'),
                confirmText: t('rules.applyReplaceConfirm')
            });
            if (!confirmed) { return; }
        }
        ruleApplyText.value = templateText(template);
        ruleApplyError.value = '';
        ruleApplyOperation.value = '';
        ruleApplyIdentity.value = null;
        ruleApplyValidationVisible.value = true;
    };

    const applyRuleDocument = async () => {
        ruleApplyValidationVisible.value = true;
        if (!await requireLogin()) { return; }
        ruleApplyError.value = '';
        ruleApplyOperation.value = '';

        const firstValidationError = ruleApplyValidationErrors.value[0];
        if (firstValidationError) {
            ruleApplyError.value = firstValidationError.message;
            return;
        }

        const document = readRuleApplyDocument();
        if (!document) { return; }

        ruleApplySaving.value = true;
        const ruleId = ruleApplyIdentity.value?.id;
        const endpoint = ruleId
            ? '/api/admin/rules/' + encodeURIComponent(ruleId) + '/apply'
            : '/api/admin/rules/apply';
        const response = await apiCall(endpoint, {
            method: ruleId ? 'PUT' : 'POST',
            body: JSON.stringify(document)
        }, { silent: true });
        ruleApplySaving.value = false;

        if (!response) {
            ruleApplyError.value = t('toast.networkError');
            return;
        }
        if (response.status === 401 || response.status === 403) {
            login();
            return;
        }
        if (!response.ok) {
            let body = {};
            try { body = await response.json(); } catch { /* use generic error below */ }
            const errors = {
                RESOURCE_VERSION_CONFLICT: t('rules.applyVersionConflict', { version: body.currentResourceVersion ?? '?' }),
                OPTIMISTIC_LOCK_CONFLICT: t('rules.applyConcurrentConflict'),
                PROTOCOL_IMMUTABLE: t('rules.applyProtocolImmutable'),
                RESOURCE_NOT_FOUND: t('rules.applyNotFound'),
                HTTP_CONNECTION_REQUIRED: t('rules.applyHttpConnectionRequired'),
                HTTP_CONNECTION_NOT_FOUND: t('rules.applyHttpConnectionNotFound'),
                HTTP_CONNECTION_DISABLED: t('rules.applyHttpConnectionDisabled'),
                DEFAULT_HTTP_CONNECTION_NOT_FOUND: t('rules.applyDefaultHttpConnectionNotFound')
            };
            ruleApplyError.value = errors[body.error]
                || (response.status === 400 ? localizeValidationError(body) : t('rules.applyFailed'));
            return;
        }

        const result = await response.json();
        ruleApplyText.value = JSON.stringify(result.resource, null, 2);
        ruleApplyIdentity.value = identityFromDocument(result.resource);
        ruleApplyOperation.value = result.operation || 'UPDATED';
        showToast(result.operation === 'CREATED' ? t('rules.applyCreated') : t('rules.applyUpdated'), 'success');
        markRulesDirty();
        await loadRules(true);
        return result;
    };

    return {
        ruleApplyText,
        ruleApplyLoading,
        ruleApplySaving,
        ruleApplyError,
        ruleApplyOperation,
        ruleApplySchema,
        ruleApplySchemaError,
        ruleApplySystemFields,
        ruleApplyValidationErrors,
        ruleApplyValidationVisible,
        createDocumentFromForm,
        createFormDraftFromDocument,
        setRuleApplyDocument,
        updateRuleApplyText,
        readRuleApplyDocument,
        resetRuleApply,
        loadRuleApplySchema,
        replaceRuleApplyTemplate,
        applyRuleDocument
    };
};
