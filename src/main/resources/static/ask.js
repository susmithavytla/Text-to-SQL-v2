'use strict';

const byId = id => document.getElementById(id);
const editor = byId('question');
const ask = byId('ask');
const composer = byId('composer');
const toggle = byId('toggle-examples');
const examples = byId('examples');
const followUp = byId('follow-up');
const followUpContext = byId('follow-up-context');
const newQuestion = byId('new-question');
const defaultPlaceholder = editor.placeholder;
let context;
let submitting = false;
// Keep only the latest continuation and display labels in this tab. Never persist them.
let continuation;

function element(tag, text) {
  const node = document.createElement(tag);
  // The question, model output, catalog labels and data cells are always untrusted text.
  if (text != null) node.textContent = text;
  return node;
}

function readable(name) {
  const words = String(name).replace(/([a-z])([A-Z])/g, '$1 $2').replaceAll('_', ' ').toLowerCase();
  return words.charAt(0).toUpperCase() + words.slice(1);
}

function display(value) {
  if (value == null) return '—';
  if (Array.isArray(value)) return value.map(display).join(', ');
  return typeof value === 'object' ? JSON.stringify(value) : String(value);
}

function fields(container, pairs) {
  container.replaceChildren();
  for (const [label, value] of Object.entries(pairs)) {
    if (value == null || value === '' || (Array.isArray(value) && !value.length)) continue;
    container.append(element('dt', label), element('dd', display(value)));
  }
}

function feedback(state, status, message = '', queryState = '') {
  byId('feedback').dataset.state = state;
  byId('status').textContent = status;
  byId('query-state').textContent = queryState;
  byId('message').textContent = message;
  byId('clarification').hidden = state !== 'clarify' || !context?.version;
}

byId('revise').addEventListener('click', () => {
  editor.focus();
  editor.setSelectionRange(editor.value.length, editor.value.length);
});

function setExamplesOpen(open) {
  examples.hidden = !open;
  toggle.setAttribute('aria-expanded', String(open));
}
toggle.addEventListener('click', () => setExamplesOpen(examples.hidden));

function showExamples(suggestions = []) {
  examples.replaceChildren();
  for (const suggestion of suggestions) {
    const example = element('button', suggestion);
    example.type = 'button';
    example.addEventListener('click', () => {
      editor.value = suggestion;
      editing();
      editor.focus();
    });
    examples.append(example);
  }
  byId('examples-panel').hidden = !examples.childElementCount;
}

function setFollowUpMode(active) {
  followUpContext.hidden = !active;
  byId('follow-up-label').textContent = active ? continuation.label : '';
  byId('question-label').textContent = active ? 'Your follow-up' : 'Your question';
  editor.setAttribute('aria-describedby', active ? 'follow-up-context privacy' : 'privacy');
  editor.placeholder = active ? 'What would you like to change or narrow down?' : defaultPlaceholder;
  byId('ask-label').textContent = active ? 'Send follow-up' : 'Ask question';
  toggle.textContent = active ? 'Try a follow-up' : 'Try an example';
  showExamples(active ? continuation.examples : context.examples);
  setExamplesOpen(active);
  editor.value = '';
  ask.disabled = true;
}

function forgetConversation() {
  continuation = undefined;
  followUp.hidden = true;
  if (!followUpContext.hidden) setFollowUpMode(false);
}

followUp.addEventListener('click', () => {
  if (submitting || !continuation) return;
  setFollowUpMode(true);
  editing();
  editor.focus();
});

newQuestion.addEventListener('click', () => {
  if (submitting) return;
  forgetConversation();
  editing();
  editor.focus();
});

window.addEventListener('pagehide', forgetConversation);

function clearResponse() {
  const response = byId('response');
  if (response.hidden) return;
  response.hidden = true;
  // Remove old financial data while a new request is pending or if it fails.
  for (const id of ['execution', 'summary', 'result', 'warnings', 'rationale', 'interpretation',
    'evidence', 'sql', 'parameters', 'confidence', 'relevance', 'factors', 'request-id']) {
    byId(id).replaceChildren();
  }
  for (const details of response.querySelectorAll('details')) details.open = false;
}

function editing() {
  if (submitting) return;
  if (followUpContext.hidden) forgetConversation();
  clearResponse();
  feedback('ready', '');
  ask.disabled = editor.disabled || !editor.value.trim();
}

function showContext(version, model) {
  if (continuation && continuation.version !== version) forgetConversation();
  const mode = {offline: 'Offline demo', live: 'Live model'}[model] || model;
  byId('context').textContent = [readable(context.domainId), version && 'Catalog v' + version, mode]
    .filter(Boolean).join(' · ');
  byId('privacy').textContent = model === 'live'
    ? 'Models may receive your question and approved context. Leave out names, IDs and secrets.'
    : 'Use the examples below for this offline demo. Leave out personal details.';
}

async function loadContext() {
  forgetConversation();
  byId('refresh').hidden = true;
  feedback('waiting', 'Loading your workspace…');
  try {
    const response = await workspace.request('/api/questions/context', {cache: 'no-store'});
    const data = await response.json();
    if (!response.ok || !data.domainId) {
      feedback('error', 'Unable to load your workspace', data.message || 'Check your sign-in and try again.');
      byId('refresh').hidden = false;
      return;
    }
    context = data;
    byId('identity').textContent = data.role.toLowerCase() === data.username
      ? readable(data.role) : data.username + ' · ' + readable(data.role);
    if (data.version) loadOverview(data);
    showContext(data.version, data.model);
    if (!data.version) {
      feedback('clarify', 'No published catalog', 'An administrator needs to publish the catalog for this domain.');
      byId('refresh').hidden = false;
      return;
    }
    editor.disabled = false;
    showExamples(data.examples);
    editing();
  } catch {
    feedback('error', 'Unable to load your workspace', 'Check your connection and sign in again.');
    byId('refresh').hidden = false;
  }
}

function renderTable(result) {
  const target = byId('result');
  target.replaceChildren();
  if (!result?.rows?.length) {
    target.append(element('p', 'No rows matched this question.'));
    return;
  }
  const {columns, rows} = result;
  const table = element('table');
  const header = table.createTHead().insertRow();
  const body = table.createTBody();
  const numeric = columns.map((_, i) => rows.some(row => typeof row[i] === 'number')
    && rows.every(row => row[i] == null || typeof row[i] === 'number'));
  const showBars = columns.length === 2 && !numeric[0] && numeric[1] && rows.length > 1
    && rows.length <= 15 && rows.every(row => row[1] != null && row[1] >= 0);
  const high = showBars && Math.max(...rows.map(row => row[1]));
  columns.forEach((column, i) => {
    const th = element('th', readable(column));
    th.scope = 'col';
    if (numeric[i]) th.className = 'numeric';
    header.append(th);
  });
  for (const row of rows) {
    const tr = body.insertRow();
    columns.forEach((_, i) => {
      const cell = tr.insertCell();
      if (numeric[i]) cell.className = 'numeric';
      if (i === 1 && high) {
        const bar = element('progress');
        bar.setAttribute('aria-hidden', 'true');
        bar.max = high;
        bar.value = row[i];
        const comparison = element('span');
        comparison.className = 'comparison';
        comparison.append(bar, display(row[i]));
        cell.append(comparison);
      } else {
        cell.append(display(row[i]));
      }
    });
  }
  target.append(table);
}

function showScores(data) {
  const factors = byId('factors');
  factors.replaceChildren();
  for (const key of ['confidence', 'relevance']) {
    const score = data[key];
    byId(key).textContent = '';
    if (!Number.isFinite(score?.score)) continue;
    const label = readable(key);
    byId(key).textContent = label + ' ' + score.score.toFixed(2);
    const panel = element('div');
    panel.append(element('h3', label + (score.level ? ' · ' + readable(score.level) : '')));
    if (score.explanation) panel.append(element('p', score.explanation));
    const list = element('dl');
    fields(list, Object.fromEntries(Object.entries(score.factors || {}).map(([name, value]) => [readable(name), value])));
    panel.append(list);
    if (score.reasonCodes?.length) {
      const reasons = element('ul');
      reasons.className = 'reasons';
      reasons.setAttribute('aria-label', label + ' reason codes');
      for (const code of score.reasonCodes) {
        const item = element('li');
        item.append(element('code', code));
        reasons.append(item);
      }
      panel.append(reasons);
    }
    factors.append(panel);
  }
  byId('quality').hidden = !factors.childElementCount;
}

function render(data) {
  const done = data.status === 'COMPLETED';
  const clarify = data.status === 'CLARIFICATION_REQUIRED';
  const explanation = data.explanation || {};
  const interpretation = data.interpretation || {};
  const execution = data.execution || {};
  const result = data.result;
  const status = done ? 'Completed' : clarify ? 'Clarification required' : data.status === 'REJECTED' ? 'Rejected' : 'Error';
  const message = data.message || data.clarification || explanation.resultSummary || 'Please review your question and try again.';
  const queryState = execution.executed === false ? 'Answer query did not run'
    : execution.executed === true && !done ? 'Answer query attempted without a result'
    : execution.executed && execution.sqlValidated ? 'SQL validated and executed' : '';
  feedback(done ? 'done' : clarify ? 'clarify' : 'error', status, done ? '' : message, queryState);
  if (data.version) {
    showContext(data.version, data.model || context.model);
    if (context.version !== data.version) {
      context.version = data.version;
      loadOverview(context);
    }
  }

  byId('answer').hidden = !done;
  if (done) {
    forgetConversation();
    const suggestions = data.followUpExamples || [];
    if (data.conversationId && (context.model !== 'offline' || suggestions.length)) {
      continuation = {
        id: data.conversationId, version: data.version, examples: suggestions,
        label: [interpretation.metrics?.join(', '), interpretation.period].filter(Boolean).join(' · ')
          || 'the previous question'
      };
      followUp.hidden = false;
    }
    const count = result?.rowCount ?? result?.rows?.length ?? 0;
    const elapsed = execution.durationMs;
    const stats = [count + (count === 1 ? ' row' : ' rows')];
    if (elapsed != null) stats.push(elapsed + ' ms');
    if (execution.cacheType === 'SEMANTIC') stats.push('Semantic match');
    else if (execution.cacheType === 'INTENT') stats.push('Intent match');
    else if (execution.cacheHit) stats.push('Plan reused');
    if (data.model === 'live' && Number.isInteger(execution.modelCalls)) {
      stats.push(execution.modelCalls + (execution.modelCalls === 1 ? ' chat stage' : ' chat stages'));
    } else if (data.model === 'offline' && !execution.cacheHit) {
      stats.push('Recorded plan');
    }
    if (execution.embeddingCalls > 0) stats.push(execution.embeddingCalls + ' embedding request');
    byId('execution').textContent = stats.join(' · ');
    byId('execution').title = execution.cacheType === 'SEMANTIC'
      ? 'Matched a previously validated question with the same metric and qualifiers. Rechecked access and SQL and ran a fresh query.'
      : execution.cacheType === 'INTENT'
      ? 'A fresh interpretation matched all stored intent fields. Rechecked SQL and ran a fresh query.'
      : execution.cacheHit
      ? 'Rechecked the saved plan and queried the database again.'
      : 'Checked this plan and queried the database.';
    byId('summary').textContent = explanation.resultSummary || data.message || '';
    renderTable(result);
  }
  const warnings = new Set([...(data.warnings || []), ...(explanation.limitations || [])]);
  if (execution.truncated || result?.truncated) warnings.add('The row limit was reached. Narrow your question to see a smaller result.');
  byId('warnings').replaceChildren(...[...warnings].map(text => element('li', text)));
  byId('warnings').hidden = !warnings.size;

  byId('analysis').hidden = !done;
  byId('rationale').textContent = explanation.queryRationale || '';
  fields(byId('interpretation'), {
    'Interpreted as': data.normalizedQuestion,
    'Metrics': interpretation.metrics,
    'Fields or groups': interpretation.dimensions,
    'Filters': interpretation.filters,
    'Period': interpretation.period,
    'Assumptions': interpretation.assumptions
  });
  fields(byId('evidence'), {
    'Business rules': data.businessDefinitionsApplied,
    'Tables': data.tablesUsed,
    'Relationships': data.relationshipsUsed
  });
  byId('evidence-details').hidden = !byId('evidence').childElementCount;
  byId('query-details').hidden = !data.sql;
  byId('sql').textContent = done ? data.sql || '' : '';
  fields(byId('parameters'), done ? data.parameters || {} : {});
  showScores(data);
  byId('request-id').textContent = [data.code, data.requestId && 'Request ' + data.requestId]
    .filter(Boolean).join(' · ');
  byId('response').hidden = !done && !warnings.size && byId('quality').hidden && !byId('request-id').textContent;
}

editor.addEventListener('input', editing);
editor.addEventListener('keydown', event => {
  if (event.key === 'Enter' && (event.ctrlKey || event.metaKey) && !ask.disabled) {
    event.preventDefault();
    composer.requestSubmit();
  }
});

composer.addEventListener('submit', async event => {
  event.preventDefault();
  const question = editor.value.trim();
  if (submitting || !question || !context?.version || question.length > editor.maxLength) return;
  submitting = true;
  setExamplesOpen(false);
  newQuestion.disabled = toggle.disabled = ask.disabled = editor.readOnly = true;
  clearResponse();
  feedback('waiting', 'Checking your question…');
  try {
    const payload = {domainId: context.domainId, question};
    if (!followUpContext.hidden) payload.conversationId = continuation.id;
    const response = await workspace.request('/api/questions', {
      method: 'POST', cache: 'no-store',
      headers: {'Content-Type': 'application/json', 'X-Requested-With': 'XMLHttpRequest'},
      body: JSON.stringify(payload)
    });
    const data = await response.json();
    if (!response.ok && data.status === 'COMPLETED') throw new Error();
    if (response.status === 409 || data.code === 'CONVERSATION_UNAVAILABLE') forgetConversation();
    render(data);
  } catch {
    feedback('error', 'Unable to read the answer', 'Check your connection and try again.');
  } finally {
    submitting = false;
    newQuestion.disabled = toggle.disabled = editor.readOnly = false;
    ask.disabled = editor.disabled || !editor.value.trim();
  }
});

byId('refresh').addEventListener('click', loadContext);
loadContext();
