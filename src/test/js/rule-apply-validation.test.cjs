const { test } = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const vm = require('node:vm');
const path = require('node:path');
const root = path.resolve(__dirname, '../../main/resources/static');
const read = name => fs.readFileSync(path.join(root, name), 'utf8');

// The console loads only the v2 schema, whose apiVersion field lists echo.mock/v2 alone.
const field = (path, extra = {}) => ({ path, type: 'string', requiredWhen: 'NEVER', ...extra });
const schema = {
  apiVersion: 'echo.mock/v2',
  kind: 'Rule',
  fields: [
    field('apiVersion', { allowedValues: ['echo.mock/v2'], requiredWhen: 'ALWAYS' }),
    field('kind', { allowedValues: ['Rule'], requiredWhen: 'ALWAYS' }),
    field('spec.protocol', { allowedValues: ['HTTP', 'JMS'], requiredWhen: 'ALWAYS' }),
    field('spec.matchKey', { requiredWhen: 'ALWAYS' }),
    field('spec.action', { allowedValues: ['MOCK', 'FORWARD'] }),
    field('spec.match', { type: 'object' })
  ]
};

function editor() {
  const Vue = { ref: value => ({ value }), computed: get => ({ get value() { return typeof get === 'function' ? get() : get.get(); } }), watch() {} };
  const context = { Vue, console, window: {}, document: {}, localStorage: { getItem: () => null } };
  vm.runInNewContext([read('utils.js'), read('match-tree.js'), read('composables/useRuleApply.js')].join('\n')
    + '\nthis.useRuleApply = useRuleApply;', context);
  const apply = context.useRuleApply({ t: key => key });
  apply.ruleApplySchema.value = schema;
  return apply;
}
const rule = (apiVersion, spec) => ({ apiVersion, kind: 'Rule', metadata: {}, spec: { protocol: 'HTTP', matchKey: '/orders', action: 'MOCK', ...spec } });
const errorsOf = (apply, document) => {
  apply.ruleApplyText.value = JSON.stringify(document);
  return JSON.parse(JSON.stringify(apply.ruleApplyValidationErrors.value)).map(error => error.code + ' ' + error.path);
};
const match = { all: [{ source: 'QUERY', name: 'a', operator: 'EQUALS', value: '1' }] };

test('rules with and without advanced conditions both pass validation', () => {
  const apply = editor();
  assert.deepEqual(errorsOf(apply, rule('echo.mock/v1', {})), []);
  assert.deepEqual(errorsOf(apply, rule('echo.mock/v1', { protocol: 'JMS', matchKey: 'ORDERS' })), []);
  assert.deepEqual(errorsOf(apply, rule('echo.mock/v2', { match })), []);
});

test('a wrong apiVersion and other values outside the list are still rejected', () => {
  const apply = editor();
  assert.deepEqual(errorsOf(apply, rule('echo.mock/v9', {})), ['SYSTEM_FIELD_READ_ONLY apiVersion']);
  assert.deepEqual(errorsOf(apply, rule('echo.mock/v1', { match })), ['SYSTEM_FIELD_READ_ONLY apiVersion']);
  assert.deepEqual(errorsOf(apply, rule('echo.mock/v1', { action: 'DROP' })), ['ALLOWED_VALUES spec.action']);
});
