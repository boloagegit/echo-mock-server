const { test } = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');

const root = path.resolve(__dirname, '../../main/resources/static');
const read = file => fs.readFileSync(path.join(root, file), 'utf8');

/* The scale in DESIGN.md. The Signal Rack (.rf…) is an illustration with its own drawing and is exempt. */
const RADIUS_PX = [2, 4, 6, 8, 12, 999];
const FONT_PX = [11, 12, 13, 14, 16, 22, 28];
const EXEMPT = /(^|[\s,>])\.rf[\w-]*/;

const rules = css => {
  const found = [];
  const flat = css.replace(/\/\*[\s\S]*?\*\//g, '');
  for (const [, selector, body] of flat.matchAll(/([^{}]+)\{([^{}]*)\}/g)) {
    for (const declaration of body.split(';')) {
      const at = declaration.indexOf(':');
      if (at > 0) found.push({ selector: selector.trim(), property: declaration.slice(0, at).trim(), value: declaration.slice(at + 1).trim() });
    }
  }
  return found;
};
const show = ({ selector, property, value }) => `${selector} { ${property}: ${value} }`;
const isRadius = property => /^border(-[a-z]+)*-radius$/.test(property);
const isFontSize = property => property === 'font-size' || property === 'font';
const rawPx = value => [...value.replace(/var\([^()]*\)/g, '').matchAll(/(\d*\.?\d+)(px|rem|em)\b/g)].map(m => m[0]);

for (const file of ['style.css', 'console.css']) {
  const declarations = rules(read(file)).filter(d => !EXEMPT.test(d.selector));

  test(`${file} takes every corner from the radius scale`, () => {
    const off = declarations.filter(d => isRadius(d.property)
      && d.value.replace(/calc\(var\(--[\w-]+\) - [^()]*(\([^()]*\))?\)|var\(--[\w-]+\)/g, '0').split(/\s+/).some(part => !/^(0|50%|inherit|!important)$/.test(part)));
    assert.deepEqual(off.map(show), []);
  });

  test(`${file} takes every text size from the type scale`, () => {
    const off = declarations.filter(d => (d.property === 'font-size' && !/^(var\(--[\w-]+\)|inherit|0)( !important)?$/.test(d.value))
      || (d.property === 'font' && /(^|\s)[\d.]+(px|rem|em|%)/.test(d.value)));
    assert.deepEqual(off.map(show), []);
  });

  test(`${file} never animates every property at once`, () => {
    const off = declarations.filter(d => d.property.startsWith('transition') && /(^|[\s,])all\b/.test(d.value));
    assert.deepEqual(off.map(show), []);
  });
}

test('the scale tokens keep their documented values', () => {
  const css = read('style.css');
  const token = name => css.match(new RegExp(`${name}: ([^;]+);`))[1];
  const radius = ['mark', 'tag', 'control', 'block', 'surface', 'full'].map(name => parseInt(token(`--radius-${name}`), 10));
  const font = ['2xs', 'xs', 'sm', 'base', 'title', 'lg', 'display'].map(name => parseInt(token(`--font-${name}`), 10));
  assert.deepEqual(radius, RADIUS_PX);
  assert.deepEqual(font, FONT_PX);
});

/* login.html is served before sign-in without style.css, so it repeats the values instead of the tokens. */
test('the sign-in page stays on the same scale', () => {
  const css = read('login.html').match(/<style>([\s\S]*?)<\/style>/)[1];
  const off = rules(css).filter(d => {
    const allowed = isRadius(d.property) ? RADIUS_PX : isFontSize(d.property) ? FONT_PX : null;
    return allowed && rawPx(d.value).some(size => !allowed.includes(parseFloat(size)) || !size.endsWith('px'));
  });
  assert.deepEqual(off.map(show), []);
});

/* Row menus sit in table cells that do not wrap. Without a column layout their items line up side by
 * side, and everything after the first one is clipped by the panel and cannot be clicked. */
test('menu items stack in one column wherever the menu is placed', () => {
  const panel = rules(read('style.css')).filter(d => d.selector === '.ui-dropdown-menu__panel');
  const value = property => panel.filter(d => d.property === property).map(d => d.value).pop();
  assert.equal(value('display'), 'grid');
  assert.equal(value('width'), 'max-content');
  assert.equal(value('max-width'), 'calc(100vw - 16px)');
});
