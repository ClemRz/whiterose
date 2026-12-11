// The pure order of the domain lists (resources/public/js/domain-lists/order.js).
// Run with `make test-js` (Node's built-in test runner, no dependencies).
import {test} from 'node:test';
import assert from 'node:assert/strict';
import {NO_COMPANY, flatOrder, groupRows, grouped, labelKey, matches, normalize, sortRows}
  from '../../resources/public/js/domain-lists/order.js';

const row = (i, name, n, extra = {}) => ({i, name, n, ...extra});
const names = rows => rows.map(r => r.name);

const domains = [
  row(0, 'b.example.com', 5, {site: 'example.com', company: 'Example'}),
  row(1, 'fcm.googleapis.com', 9, {site: 'googleapis.com', company: 'Google'}),
  row(2, 'a.example.com', 5, {site: 'example.com', company: 'Example'}),
  row(3, 'example.com', 1, {site: 'example.com', company: 'Example'}),
  row(4, 'zz.local', 2),
];

test('labelKey reverses the labels and ignores case and a trailing dot', () => {
  assert.equal(labelKey('A.Example.com.'), 'com.example.a');
  assert.equal(labelKey('localhost'), 'localhost');
});

test('as listed keeps the server order', () => {
  assert.deepEqual(names(sortRows([...domains].reverse(), 'listed', 'domains')),
                   ['b.example.com', 'fcm.googleapis.com', 'a.example.com', 'example.com', 'zz.local']);
});

test('busiest first, ties by name', () => {
  assert.deepEqual(names(sortRows(domains, 'busiest', 'domains')),
                   ['fcm.googleapis.com', 'a.example.com', 'b.example.com', 'zz.local', 'example.com']);
});

test('A–Z sorts domains by reversed labels, so a site and its subdomains sit together', () => {
  assert.deepEqual(names(sortRows(domains, 'az', 'domains')),
                   ['example.com', 'a.example.com', 'b.example.com', 'fcm.googleapis.com', 'zz.local']);
});

test('A–Z sorts companies by name, ignoring case', () => {
  const companies = [row(0, 'meta', 1), row(1, 'Google', 3), row(2, 'Amazon', 2)];
  assert.deepEqual(names(sortRows(companies, 'az', 'companies')), ['Amazon', 'Google', 'meta']);
});

test('sorting does not change the rows given', () => {
  const given = [...domains];
  sortRows(given, 'busiest', 'domains');
  assert.deepEqual(given, domains);
});

test('Site and Company group domains only; the rest is drawn flat, busiest first', () => {
  assert.equal(grouped('site', 'domains'), true);
  assert.equal(grouped('company', 'domains'), true);
  assert.equal(grouped('site', 'companies'), false);
  assert.equal(grouped('az', 'domains'), false);
  assert.equal(flatOrder('site'), 'busiest');
  assert.equal(flatOrder('company'), 'busiest');
  assert.equal(flatOrder('az'), 'az');
});

test('Site groups by registrable domain, busiest group first, rows busiest first', () => {
  const groups = groupRows(domains, 'site');
  assert.deepEqual(groups.map(g => [g.key, g.n, names(g.rows)]), [
    ['example.com', 11, ['a.example.com', 'b.example.com', 'example.com']],
    ['googleapis.com', 9, ['fcm.googleapis.com']],
    ['zz.local', 2, ['zz.local']],   // no site: the name itself
  ]);
});

test('Company groups by company, the domains TrackerDB does not list last whatever their lookups', () => {
  const rows = [...domains, row(5, 'busy.example.org', 50)];
  assert.deepEqual(groupRows(rows, 'company').map(g => [g.key, g.n]),
                   [['Example', 11], ['Google', 9], [NO_COMPANY, 52]]);
});

test('the filter matches the name, the company or the via domain, ignoring case', () => {
  const q = normalize('  GOOGLE ');
  assert.equal(q, 'google');
  assert.equal(matches(domains[1], q), true);                                  // by company
  assert.equal(matches(row(0, 'gstatic.com', 1, {company: 'Google'}), q), true);
  assert.equal(matches(row(0, 'Alphabet', 1, {via: 'google.com'}), q), true);   // a company, by its via domain
  assert.equal(matches(domains[0], q), false);
  assert.equal(matches(domains[4], q), false);                                 // no company
  assert.equal(matches(domains[0], normalize('')), true, 'an empty filter keeps every row');
});
