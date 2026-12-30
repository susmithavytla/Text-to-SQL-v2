'use strict';

const byId = id => document.getElementById(id);
const file = byId('file');
const sample = byId('sample');
const domain = byId('domain');
const publish = byId('publish');
const statusLine = byId('status');
const errorLine = byId('error');
const validId = /^[a-z][a-z0-9_-]{0,62}$/;

// Confirm this tab still belongs to the active administrator when opening the page.
const adminSession = workspace.current().catch(() => location.replace('/login.html'));

let preview = null;
let active = null;
let checkedId = '';
let publishing = false;
let lookupGeneration = 0;
let loadGeneration = 0;

function emptyPanel(id, message) {
  const hint = document.createElement('p');
  hint.className = 'empty';
  hint.textContent = message;
  byId(id).replaceChildren(hint);
}

function render(id, catalog) {
  const summary = byId('catalog-summary').content.cloneNode(true);
  const values = {
    name: catalog.domain.name,
    version: 'v' + catalog.version,
    id: catalog.domain.id,
    source: catalog.sourceRef,
    schema: catalog.schema + ' · ' + catalog.dialect,
    tables: catalog.tables.length,
    links: catalog.relationships.length,
    rules: catalog.businessDefinitions.length
  };
  for (const field of summary.querySelectorAll('[data-field]')) {
    field.textContent = values[field.dataset.field];
  }
  for (const rule of catalog.businessDefinitions) {
    const term = document.createElement('dt');
    const description = document.createElement('dd');
    term.textContent = rule?.term || 'Unnamed definition';
    description.textContent = rule?.definition || 'Missing definition';
    summary.querySelector('.definitions').append(term, description);
  }
  summary.querySelector('pre').textContent = JSON.stringify(catalog, null, 2);
  byId(id).replaceChildren(summary);
}

// Check the preview shape only. The server validates all metadata and access rules.
function parseCatalog(text) {
  let data;
  try {
    data = JSON.parse(text);
  } catch {
    throw new Error('Invalid JSON. Check the file and try again.');
  }
  if (typeof data?.domain?.id !== 'string' || !validId.test(data.domain.id) ||
      typeof data.domain.name !== 'string' || !data.domain.name.trim() ||
      !Number.isSafeInteger(data.version) || data.version < 1) {
    throw new Error('Use a valid domain ID, a domain name and a positive integer version.');
  }
  if (![data.sourceRef, data.schema, data.dialect].every(value => typeof value === 'string') ||
      ![data.tables, data.relationships, data.businessDefinitions].every(Array.isArray)) {
    throw new Error('Check the source, schema, dialect, tables, relationships and business definitions.');
  }
  return data;
}

async function apiError(response) {
  const error = await response.json().catch(() => ({}));
  const message = error?.message || 'Request failed (HTTP ' + response.status + ').';
  return new Error([error?.code, message, error?.path, error?.requestId].filter(Boolean).join(' · '));
}

function updateDecision() {
  publish.disabled = true;
  publish.textContent = 'Publish catalog';
  if (!preview) return;
  const {id} = preview.data.domain;
  if (checkedId !== id || domain.value.trim() !== id) {
    statusLine.textContent = 'Check the active version for ' + id + ' before publishing.';
    return;
  }
  const pending = preview.data.version;
  if (active && active.version >= pending) {
    statusLine.textContent = id + ' v' + active.version + ' is active. Choose a newer version to publish.';
    return;
  }
  statusLine.textContent = active
    ? 'Publishing replaces the active version of ' + id + ' (v' + active.version + ') with v' + pending + '.'
    : 'Publishing activates ' + id + ' v' + pending + ' for the first time.';
  publish.textContent = 'Publish ' + id + ' v' + pending;
  publish.disabled = publishing;
}

async function checkActive() {
  const current = ++lookupGeneration;
  const id = domain.value.trim();
  checkedId = '';
  active = null;
  publish.disabled = true;
  errorLine.textContent = '';
  if (!validId.test(id)) {
    emptyPanel('active', 'Enter a valid domain ID to check its version.');
    statusLine.textContent = '';
    errorLine.textContent = 'Start with a lowercase letter. Use only lowercase letters, digits, hyphens and underscores.';
    return;
  }
  emptyPanel('active', 'Checking ' + id + '…');
  statusLine.textContent = 'Checking the active version…';
  try {
    const response = await workspace.request('/api/domains/' + encodeURIComponent(id), {cache: 'no-store'});
    let result = null;
    if (response.ok) {
      result = parseCatalog(await response.text());
      if (result.domain.id !== id) throw new Error('The server returned a different domain.');
    } else if (response.status !== 404) {
      throw await apiError(response);
    }
    // Ignore an earlier lookup if the user changed the domain or selected a different file.
    if (current !== lookupGeneration) return;
    checkedId = id;
    active = result;
    if (active) {
      render('active', active);
      statusLine.textContent = id + ' v' + active.version + ' is active.';
    } else {
      emptyPanel('active', 'No active catalog for ' + id + '.');
      statusLine.textContent = 'No active catalog for ' + id + '.';
    }
    updateDecision();
  } catch (error) {
    if (current !== lookupGeneration) return;
    emptyPanel('active', 'Version check unavailable.');
    statusLine.textContent = '';
    errorLine.textContent = 'Could not check this domain. ' + error.message;
  }
}

async function loadPreview(read) {
  const current = ++loadGeneration;
  ++lookupGeneration;
  preview = null;
  publish.disabled = true;
  publish.textContent = 'Publish catalog';
  errorLine.textContent = '';
  if (!read) {
    domain.disabled = byId('lookup').disabled = false;
    emptyPanel('preview', 'Choose a file or sample to preview its contents.');
    emptyPanel('active', 'Check a domain ID to see its active version.');
    statusLine.textContent = 'Select a catalog to enable publishing.';
    return;
  }
  domain.disabled = byId('lookup').disabled = true;
  statusLine.textContent = 'Reading catalog…';
  emptyPanel('preview', 'Reading catalog…');
  emptyPanel('active', 'Waiting for the domain ID.');
  try {
    const text = await read();
    if (current !== loadGeneration) return;
    const data = parseCatalog(text);
    preview = {data, text};
    render('preview', data);
    domain.value = data.domain.id;
    checkActive();
  } catch (error) {
    if (current !== loadGeneration) return;
    emptyPanel('preview', 'Choose another file or sample.');
    emptyPanel('active', 'Check a domain ID to see its active version.');
    statusLine.textContent = '';
    errorLine.textContent = error.message;
  } finally {
    if (current === loadGeneration) {
      domain.disabled = byId('lookup').disabled = false;
    }
  }
}

file.addEventListener('change', () => {
  const selected = file.files[0];
  if (!selected) return;
  sample.value = '';
  file.value = '';
  loadPreview(() => selected.text());
});

sample.addEventListener('change', () => {
  const name = sample.value;
  if (!name) return loadPreview(null);
  loadPreview(async () => {
    const response = await workspace.request('/samples/' + name);
    if (!response.ok) throw new Error('Could not load the sample. Choose a file or try again.');
    return response.text();
  });
});

domain.addEventListener('input', () => {
  ++lookupGeneration;
  checkedId = '';
  emptyPanel('active', 'Check the entered domain to view its active version.');
  statusLine.textContent = '';
  errorLine.textContent = '';
  updateDecision();
});

byId('lookup-form').addEventListener('submit', event => {
  event.preventDefault();
  checkActive();
});

publish.addEventListener('click', async () => {
  if (publishing || publish.disabled || !preview) return;
  publishing = true;
  const inputs = [file, sample, domain, byId('lookup'), publish];
  for (const input of inputs) input.disabled = true;
  errorLine.textContent = '';
  statusLine.textContent = 'Publishing…';
  try {
    const response = await workspace.request('/api/domains', {
      method: 'POST',
      headers: {'Content-Type': 'application/json', 'X-Requested-With': 'XMLHttpRequest'},
      body: preview.text
    });
    if (!response.ok) throw await apiError(response);
    const receipt = await response.json();
    if (receipt.status !== 'ACTIVE' || receipt.domainId !== preview.data.domain.id ||
        receipt.version !== preview.data.version) {
      throw new Error('Unexpected publication receipt.');
    }
    active = preview.data;
    render('active', active);
    statusLine.textContent = receipt.domainId + ' v' + receipt.version + ' is active. Request ' + receipt.requestId;
  } catch (error) {
    checkedId = '';
    emptyPanel('active', 'Check the active version again before retrying.');
    statusLine.textContent = '';
    errorLine.textContent = 'Publication was not confirmed. ' + error.message;
  } finally {
    publishing = false;
    for (const input of inputs) input.disabled = input === publish;
    publish.textContent = 'Publish catalog';
  }
});
