#!/usr/bin/env node
const fs = require('fs');
const path = require('path');

const root = process.cwd();
const javaRoot = path.join(root, 'src', 'test', 'java');
const browserRoot = path.join(root, 'src', 'test', 'browser');

function files(dir, suffix) {
  if (!fs.existsSync(dir)) return [];
  const result = [];
  for (const entry of fs.readdirSync(dir, {withFileTypes: true})) {
    const full = path.join(dir, entry.name);
    if (entry.isDirectory()) result.push(...files(full, suffix));
    else if (entry.name.endsWith(suffix)) result.push(full);
  }
  return result;
}

const unit = files(javaRoot, '.java').filter(f => !/IntegrationTest\.java$|ExternalChannel(?:Test|ContractTest)\.java$/.test(f));
const integration = files(javaRoot, '.java').filter(f => /IntegrationTest\.java$/.test(f));
const external = files(javaRoot, '.java').filter(f => /ExternalChannel(?:Test|ContractTest)\.java$/.test(f));
const browser = files(browserRoot, '.spec.js');

const args = process.argv.slice(2);
const requestedLayer = args[args.indexOf('--layer') + 1];
const requireResults = args.includes('--require-results');

const required = [
  ['unit', unit],
  ['gateway-integration', integration],
  ['browser', browser],
  ['external-channel', external]
];
const missing = required.filter(([, list]) => list.length === 0).map(([name]) => name);
if (missing.length) {
  console.error(`Test layer guard failed: missing test sources for ${missing.join(', ')}`);
  process.exit(1);
}

const counts = {unit: unit.length, 'gateway-integration': integration.length,
  browser: browser.length, 'external-channel': external.length};
if (requestedLayer && !(requestedLayer in counts)) {
  console.error(`Test layer guard failed: unknown layer ${requestedLayer}`);
  process.exit(1);
}
if (requestedLayer && counts[requestedLayer] === 0) {
  console.error(`Test layer guard failed: ${requestedLayer} has zero test sources`);
  process.exit(1);
}

function resultFiles(layer) {
  const reportRoot = path.join(root, 'target', 'surefire-reports');
  const reports = files(reportRoot, '.xml').filter(f => path.basename(f).startsWith('TEST-'));
  if (layer === 'external-channel') return reports.filter(f => /ExternalChannel/.test(path.basename(f)));
  if (layer === 'gateway-integration') return reports.filter(f => /IntegrationTest|SessionsHandlerRouteTest/.test(path.basename(f)));
  return reports.filter(f => !/IntegrationTest|ExternalChannel|SessionsHandlerRouteTest/.test(path.basename(f)));
}

if (requireResults) {
  if (!requestedLayer || requestedLayer === 'browser') {
    console.error('--require-results needs a Java test layer');
    process.exit(1);
  }
  const reports = resultFiles(requestedLayer);
  const executed = reports.reduce((total, file) => {
    const xml = fs.readFileSync(file, 'utf8');
    const tests = xml.match(/<testsuite\b[^>]*\btests="(\d+)"/);
    const skipped = xml.match(/<testsuite\b[^>]*\bskipped="(\d+)"/);
    return total + Math.max(0, (tests ? Number(tests[1]) : 0) - (skipped ? Number(skipped[1]) : 0));
  }, 0);
  if (executed === 0) {
    console.error(`Test layer guard failed: ${requestedLayer} executed zero tests`);
    process.exit(1);
  }
  console.log(`TEST_LAYER_STATUS=${requestedLayer.toUpperCase().replaceAll('-', '_')}:PASSED tests=${executed}`);
} else if (requestedLayer) {
  console.log(`TEST_LAYER_STATUS=${requestedLayer.toUpperCase().replaceAll('-', '_')}:NOT_REQUESTED sources=${counts[requestedLayer]}`);
} else {
  console.log(`Test layers: unit=${unit.length}, gateway-integration=${integration.length}, browser=${browser.length}, external-channel=${external.length}`);
}
