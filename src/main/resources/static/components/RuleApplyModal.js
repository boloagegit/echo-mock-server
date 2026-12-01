/** RuleApplyModal - K8s style declarative JSON rules editor. */
const RuleApplyModal = {
  inject: ['t'],
  props: {
    active: Boolean,
    documentText: String,
    loading: Boolean,
    saving: Boolean,
    error: String,
    operation: String,
    schema: Object,
    schemaError: String,
    validationErrors: { type: Array, default: () => [] },
    jmsEnabled: Boolean,
    systemFields: { type: Object, default: () => ({}) }
  },
  emits: ['close', 'apply', 'replace-template', 'update:documentText'],
  data() {
    return {
      localFormatError: '',
      inspectorMode: 'summary',
      fieldSearch: ''
    };
  },
  computed: {
    parsedDocument() {
      try { return JSON.parse(this.documentText || '{}'); } catch { return null; }
    },
    metadata() { return this.parsedDocument?.metadata || {}; },
    spec() { return this.parsedDocument?.spec || {}; },
    resourceMode() { return this.metadata.id ? this.t('rules.applyUpdateMode') : this.t('rules.applyCreateMode'); },
    visibleError() { return this.localFormatError || this.error || this.validationErrors[0]?.message || ''; },
    inspectorTabs() {
      return [
        { value: 'summary', label: this.t('rules.applySummaryTab'), id: 'rule-apply-tab-summary', panelId: 'rule-apply-panel-summary' },
        { value: 'fields', label: this.t('rules.applyFieldReference'), id: 'rule-apply-tab-fields', panelId: 'rule-apply-panel-fields' },
      ];
    },
    applicableFields() {
      const protocol = this.spec.protocol;
      const action = this.spec.action || 'MOCK';
      const faulting = this.spec.faultType && this.spec.faultType !== 'NONE';
      const faultExcluded = new Set([
        'spec.responseId', 'spec.responseBody', 'spec.responseDescription',
        'spec.responseHeaders', 'spec.sseEnabled', 'spec.sseLoopEnabled',
        'spec.responseContentType', 'spec.forwardTargetMode', 'spec.httpTargetConnectionId',
        'spec.jmsTargetConnectionId', 'spec.forwardOriginalHost', 'spec.forwardOverrides'
      ]);
      return (this.schema?.fields || []).filter(field => {
        const protocolMatches = !field.protocols?.length || !protocol || field.protocols.includes(protocol);
        const actionMatches = !field.actions?.length || field.actions.includes(action);
        const connectionResetStatus = faulting
          && this.spec.faultType === 'CONNECTION_RESET'
          && field.path === 'spec.status';
        return protocolMatches && actionMatches
          && (field.path !== 'spec.forwardOriginalHost'
            || (this.spec.forwardTargetMode || 'ORIGINAL_HOST') === 'ORIGINAL_HOST')
          && !(faulting && faultExcluded.has(field.path))
          && !connectionResetStatus;
      });
    },
    filteredFields() {
      const query = this.fieldSearch.trim().toLocaleLowerCase();
      if (!query) { return this.applicableFields; }
      return this.applicableFields.filter(field => [
        field.path,
        this.fieldDescription(field),
        ...(field.allowedValues || [])
      ].join(' ').toLocaleLowerCase().includes(query));
    }
  },
  watch: {
    active(isActive) {
      if (isActive) {
        this.localFormatError = '';
        this.$nextTick(() => this.$refs.editorInput?.focus());
      }
    }
  },
  mounted() {
    if (this.active) { this.$nextTick(() => this.$refs.editorInput?.focus()); }
  },
  methods: {
    updateDocument(event) {
      this.localFormatError = '';
      this.$emit('update:documentText', event.target.value);
    },
    formatDocument() {
      try {
        const formatted = JSON.stringify(JSON.parse(this.documentText), null, 2);
        this.localFormatError = '';
        this.$emit('update:documentText', formatted);
        this.$nextTick(() => this.$refs.editorInput?.focus());
      } catch {
        this.localFormatError = this.t('rules.applyInvalidJson');
        this.$refs.editorInput?.focus();
      }
    },
    fieldDescription(field) {
      const suffix = field.path.split('.').map(part => part.charAt(0).toUpperCase() + part.slice(1)).join('');
      return this.t('rules.applyField' + suffix);
    },
    fieldType(field) {
      const suffix = field.type.charAt(0).toUpperCase() + field.type.slice(1);
      return this.t('rules.applyType' + suffix);
    },
    fieldRequirement(field) {
      if (this.spec.faultType === 'CONNECTION_RESET' && field.path === 'spec.status') {
        return this.t('rules.applyOptional');
      }
      const keys = {
        ALWAYS: 'rules.applyRequiredAlways',
        HTTP: 'rules.applyRequiredHttp',
        EXISTING_RESOURCE: 'rules.applyRequiredExisting',
        HTTP_FORWARD_CONNECTION: 'rules.applyRequiredConnection',
        JMS_FORWARD_CONNECTION: 'rules.applyRequiredJmsConnection'
      };
      return field.requiredWhen ? this.t(keys[field.requiredWhen]) : this.t('rules.applyOptional');
    },
    fieldDefault(field) {
      if (field.defaultValue == null) { return null; }
      return typeof field.defaultValue === 'string'
        ? field.defaultValue
        : JSON.stringify(field.defaultValue);
    }
  },
  template: /* html */`
    <div class="rule-apply-inline">
        <div class="modal-body rule-apply-body" :inert="saving" :aria-busy="saving">
          <div class="rule-apply-editor-pane">
            <div class="rule-apply-toolbar">
              <div class="rule-apply-template-controls" role="group" :aria-label="t('rules.applyTemplates')">
                <ui-button class="btn btn-sm btn-secondary" @click="$emit('replace-template','HTTP_MOCK')"><i class="bi bi-reply" aria-hidden="true"></i> {{t('rules.applyHttpMockTemplate')}}</ui-button>
                <ui-button class="btn btn-sm btn-secondary" @click="$emit('replace-template','HTTP_FORWARD')"><i class="bi bi-box-arrow-up-right" aria-hidden="true"></i> {{t('rules.applyHttpForwardTemplate')}}</ui-button>
                <ui-button class="btn btn-sm btn-secondary" @click="$emit('replace-template','HTTP_FAULT')"><i class="bi bi-lightning" aria-hidden="true"></i> {{t('rules.applyHttpFaultTemplate')}}</ui-button>
                <ui-button class="btn btn-sm btn-secondary" @click="$emit('replace-template','JMS')" :disabled="!jmsEnabled"><i class="bi bi-envelope" aria-hidden="true"></i> {{t('rules.applyJmsTemplate')}}</ui-button>
              </div>
              <span class="rule-apply-document-state">
                <i class="bi" :class="metadata.id ? 'bi-pencil-square' : 'bi-plus-circle'" aria-hidden="true"></i>
                {{resourceMode}}
              </span>
              <ui-button class="btn btn-sm btn-secondary" @click="formatDocument" :disabled="loading"><i class="bi bi-braces" aria-hidden="true"></i> {{t('rules.applyFormat')}}</ui-button>
            </div>

            <div class="rule-apply-system-area">
              <div class="rule-apply-system-heading">
                <i class="bi bi-lock" aria-hidden="true"></i>
                <span>{{t('rules.applySystemFields')}}</span>
              </div>
              <dl class="rule-apply-system-grid">
                <div><dt>apiVersion</dt><dd><code>{{systemFields.apiVersion}}</code></dd></div>
                <div><dt>kind</dt><dd><code>{{systemFields.kind}}</code></dd></div>
                <div><dt>metadata.id</dt><dd><code :title="systemFields.id">{{systemFields.id || t('rules.applyServerGenerated')}}</code></dd></div>
                <div><dt>metadata.resourceVersion</dt><dd><code>{{systemFields.resourceVersion ?? t('rules.applyAfterCreate')}}</code></dd></div>
              </dl>
            </div>
            <p id="ruleApplyReplaceNotice" class="rule-apply-replace-notice">
              <i class="bi bi-info-circle" aria-hidden="true"></i>
              <span>{{t('rules.applyFullStateWarning')}}</span>
            </p>

            <div class="rule-apply-editor-shell" :class="{'is-loading':loading, 'has-error':visibleError}">
              <div v-if="loading" class="rule-apply-loading loading-reveal"><i class="bi bi-arrow-clockwise spin" aria-hidden="true"></i> {{t('rules.loading')}}</div>
              <textarea ref="editorInput" class="rule-apply-textarea" :value="documentText" @input="updateDocument" @keydown.ctrl.enter.prevent="$emit('apply')" @keydown.meta.enter.prevent="$emit('apply')" :aria-label="t('rules.applyEditorLabel')" :aria-invalid="!!visibleError" aria-describedby="ruleApplyReplaceNotice ruleApplyFeedback" spellcheck="false" autocapitalize="off" autocomplete="off"></textarea>
            </div>
            <div v-if="visibleError" id="ruleApplyFeedback" class="rule-apply-feedback is-error" role="alert">
              <i class="bi bi-exclamation-circle" aria-hidden="true"></i><span>{{visibleError}}</span>
            </div>
            <div v-else-if="operation" id="ruleApplyFeedback" class="rule-apply-feedback is-success" role="status">
              <i class="bi bi-check-circle" aria-hidden="true"></i><span>{{operation==='CREATED' ? t('rules.applyCreatedCanonical') : t('rules.applyUpdatedCanonical')}}</span>
            </div>
            <div v-else-if="schema && spec.matchKey" id="ruleApplyFeedback" class="rule-apply-feedback is-valid" role="status">
              <i class="bi bi-check2" aria-hidden="true"></i><span>{{t('rules.applyValidationPassed')}}</span>
            </div>
          </div>

          <aside class="rule-apply-inspector" :aria-label="t('rules.applyInspector')">
            <ui-tabs class="rule-apply-inspector-switch" variant="compact" v-model="inspectorMode"
              :items="inspectorTabs" :aria-label="t('rules.applyInspector')"></ui-tabs>

            <div v-if="inspectorMode==='summary'" id="rule-apply-panel-summary" class="rule-apply-inspector-content" role="tabpanel" aria-labelledby="rule-apply-tab-summary">
              <section v-if="validationErrors.length" class="rule-apply-issues" aria-labelledby="ruleApplyIssuesHeading">
                <div id="ruleApplyIssuesHeading" class="rule-apply-section-heading">{{t('rules.applyIssues', {count:validationErrors.length})}}</div>
                <ol>
                  <li v-for="item in validationErrors" :key="item.path + item.code">
                    <div><code>{{item.path}}</code><span v-if="item.line">{{t('rules.applyLine', {line:item.line})}}</span></div>
                    <p>{{item.message}}</p>
                  </li>
                </ol>
              </section>

              <section class="rule-apply-summary">
                <div class="rule-apply-section-heading">{{t('rules.applyResource')}}</div>
                <dl class="rule-apply-kv">
                  <div><dt>{{t('rules.applyMode')}}</dt><dd>{{resourceMode}}</dd></div>
                  <div><dt>{{t('rules.applyProtocol')}}</dt><dd><code>{{spec.protocol || '—'}}</code></dd></div>
                  <div><dt>{{t('rules.applyMatchKey')}}</dt><dd><code>{{spec.matchKey || '—'}}</code></dd></div>
                  <div><dt>{{t('rules.applyRuleId')}}</dt><dd><code :title="metadata.id">{{metadata.id || t('rules.applyServerGenerated')}}</code></dd></div>
                  <div><dt>{{t('rules.applyResourceVersion')}}</dt><dd><code>{{metadata.resourceVersion ?? t('rules.applyAfterCreate')}}</code></dd></div>
                </dl>
              </section>

              <section class="rule-apply-guidance">
                <div class="rule-apply-section-heading">{{t('rules.applyBehavior')}}</div>
                <ul>
                  <li><i class="bi bi-file-earmark-check"></i><span>{{t('rules.applyFullState')}}</span></li>
                  <li><i class="bi bi-shield-check"></i><span>{{t('rules.applyVersionSafety')}}</span></li>
                  <li><i class="bi bi-diagram-2"></i><span>{{t('rules.applySharedResponseSafety')}}</span></li>
                </ul>
              </section>
            </div>

            <div v-else id="rule-apply-panel-fields" class="rule-apply-field-reference" role="tabpanel" aria-labelledby="rule-apply-tab-fields">
              <label class="visually-hidden" for="ruleApplyFieldSearch">{{t('rules.applyFieldSearch')}}</label>
              <div class="rule-apply-field-search">
                <i class="bi bi-search" aria-hidden="true"></i>
                <input id="ruleApplyFieldSearch" v-model="fieldSearch" :placeholder="t('rules.applyFieldSearch')">
              </div>
              <p class="rule-apply-field-scope">{{t('rules.applyFieldScope', {protocol:spec.protocol || t('rules.applyAllProtocols')})}}</p>
              <div v-if="schemaError" class="rule-apply-reference-empty" role="alert">{{schemaError}}</div>
              <div v-else-if="!filteredFields.length" class="rule-apply-reference-empty">{{t('rules.applyNoMatchingFields')}}</div>
              <div v-else class="rule-apply-field-list">
                <details v-for="field in filteredFields" :key="field.path" class="rule-apply-field-item">
                  <summary>
                    <code>{{field.path}}</code>
                    <span>{{fieldType(field)}} · {{fieldRequirement(field)}}</span>
                  </summary>
                  <div class="rule-apply-field-detail">
                    <p>{{fieldDescription(field)}}</p>
                    <dl>
                      <div v-if="field.allowedValues?.length"><dt>{{t('rules.applyAllowedValues')}}</dt><dd><code>{{field.allowedValues.join(' | ')}}</code></dd></div>
                      <div v-if="field.minimum!=null || field.maximum!=null"><dt>{{t('rules.applyValueRange')}}</dt><dd><code>{{field.minimum ?? '—'}} … {{field.maximum ?? '∞'}}</code></dd></div>
                      <div v-if="field.maxLength!=null"><dt>{{t('rules.applyMaxLength')}}</dt><dd>{{field.maxLength}}</dd></div>
                      <div v-if="fieldDefault(field)!=null"><dt>{{t('rules.applyDefaultValue')}}</dt><dd><code>{{fieldDefault(field)}}</code></dd></div>
                      <div v-if="field.readOnly"><dt>{{t('rules.applyValueSource')}}</dt><dd>{{t('rules.applySystemDerived')}}</dd></div>
                    </dl>
                  </div>
                </details>
              </div>
            </div>
          </aside>
        </div>

        <div class="modal-footer rule-apply-footer">
          <span class="rule-apply-shortcut"><kbd>{{t('rules.applyShortcutControlKey')}}</kbd><span>+</span><kbd>{{t('rules.applyShortcutEnterKey')}}</kbd> {{t('rules.applyShortcut')}}</span>
          <ui-button variant="quiet" @click="$emit('close')" :disabled="saving">{{t('modal.cancel')}}</ui-button>
          <ui-button class="btn btn-primary" @click="$emit('apply')" :disabled="saving || loading">
            <i class="bi" :class="saving ? 'bi-arrow-clockwise spin' : 'bi-check2-circle'" aria-hidden="true"></i>
            {{saving ? t('rules.applying') : t('rules.applyAction')}}
          </ui-button>
        </div>
    </div>
  `
};
