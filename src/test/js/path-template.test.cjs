const { test } = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const vm = require('node:vm');
const path = require('node:path');
const root = path.resolve(__dirname, '../../main/resources/static');
const read = name => fs.readFileSync(path.join(root, name), 'utf8');

function load() {
  const Vue = { ref: value => ({ value }), computed: get => ({ get value() { return typeof get === 'function' ? get() : get.get(); } }), watch() {} };
  const context = { Vue, console, window: {}, document: {}, localStorage: { getItem: () => null } };
  vm.runInNewContext([read('utils.js'), read('match-tree.js'), read('composables/useRuleApply.js')].join('\n')
    + '\nthis.api = { hasPathVariables, fillPathVariables, ruleTestPath, useRuleApply };', context);
  return context.api;
}
const plain = value => JSON.parse(JSON.stringify(value));

test('path variables use the same names as the server', () => {
  const { hasPathVariables } = load();
  for (const yes of ['/users/{id}', '/{a}/{b}', '/f/{n}.json', '/{user-id}', '/{a.b}', '/{使用者}', '/{{id}}']) { assert.equal(hasPathVariables(yes), true, yes); }
  for (const no of ['', null, undefined, '/users', '/users/*', '/{}', '/{a', '/a}', '/{a b}', '/{id:[0-9]+}']) { assert.equal(hasPathVariables(no), false, String(no)); }
});

test('the rule test requests a path the rule matches', () => {
  const { ruleTestPath, fillPathVariables } = load();
  assert.equal(ruleTestPath({ matchKey: '*' }), '/test');
  assert.equal(ruleTestPath({ matchKey: '/users/*' }), '/users/*');
  assert.equal(ruleTestPath({ matchKey: '/users/{id}/f/{n}.json' }), '/users/id/f/n.json');
  assert.equal(ruleTestPath({ matchKey: '/users/{id}', pathTemplate: true }), '/users/id');
  assert.equal(ruleTestPath({ matchKey: '/users/{id}', pathTemplate: false }), '/users/{id}');
  assert.equal(fillPathVariables('/users/{id}/orders', '123'), '/users/123/orders');
});

test('the rule file carries the setting only for HTTP paths with variables', () => {
  const { useRuleApply } = load();
  const apply = useRuleApply({ t: key => key });
  const spec = form => plain(apply.createDocumentFromForm({ form, conditions: [], responseBody: '' })).spec;
  assert.equal(spec({ protocol: 'HTTP', matchKey: '/users/{id}' }).pathTemplate, true);
  assert.equal(spec({ protocol: 'HTTP', matchKey: '/users/{id}', pathTemplate: false }).pathTemplate, false);
  assert.equal(spec({ protocol: 'HTTP', matchKey: '/users', pathTemplate: true }).pathTemplate ?? null, null);
  assert.equal(spec({ protocol: 'JMS', matchKey: 'Q.{id}' }).pathTemplate ?? null, null);
  const draft = apply.createFormDraftFromDocument({ apiVersion: 'echo.mock/v1', kind: 'Rule', spec: { protocol: 'HTTP', matchKey: '/users/{id}', pathTemplate: false } });
  assert.equal(draft.form.pathTemplate, false);
});
