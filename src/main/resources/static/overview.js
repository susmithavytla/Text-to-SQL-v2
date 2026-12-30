'use strict';

// Render only the sections returned by the authenticated overview endpoint.
const loadOverview = (() => {
  const get = id => document.getElementById(id);
  const panel = get('overview');
  const target = get('overview-data');
  const refresh = get('reload-overview');
  const message = get('overview-message');
  const inr = new Intl.NumberFormat('en-IN', {
    style: 'currency', currency: 'INR', minimumFractionDigits: 0, maximumFractionDigits: 2
  });
  const date = new Intl.DateTimeFormat('en-GB', {
    day: 'numeric', month: 'short', year: 'numeric', timeZone: 'UTC'
  });

  function amount(value) {
    return Number.isFinite(value) ? inr.format(value) : '—';
  }

  function day(value) {
    return value ? date.format(new Date(value)) : '—';
  }

  function section(title, values, id, renderRow, emptyText) {
    const box = element('section');
    box.id = id;
    const heading = element('h2', title);
    heading.append(element('span', values.length));
    box.append(heading);
    const list = element('ul');
    for (const item of values) {
      const [name, caption, value, description] = renderRow(item);
      const row = element('li');
      const label = element('div');
      const number = element('div');
      label.append(element('strong', name), element('small', caption));
      number.append(element('strong', value), element('small', description));
      row.append(label, number);
      list.append(row);
    }
    box.append(values.length ? list : element('p', emptyText));
    return box;
  }

  function personal(reports) {
    const grid = element('div');
    grid.className = 'holdings';
    grid.append(section('Accounts', reports.accounts, 'accounts', item => {
      const holder = {PRIMARY: 'Joint · Primary holder', JOINT: 'Joint holder', SOLE: 'Sole holder'}[item.holder];
      return [readable(item.kind), [holder, readable(item.status)].filter(Boolean).join(' · '),
        amount(item.balance), 'As of ' + day(item.balance_as_of)];
    }, 'No accounts to display.'));
    grid.append(section('Loans', reports.loans, 'loans', item => [
      item.kind === 'CARD' ? 'Credit card loan' : readable(item.kind) + ' loan',
      item.disbursed_on ? 'Issued ' + day(item.disbursed_on) : 'Pending disbursement',
      amount(item.principal), 'Principal'
    ], 'No loans to display.'));
    return grid;
  }

  function branch(reports) {
    const metrics = element('dl');
    metrics.id = 'metrics';
    for (const [title, value] of [
      ['Loans issued', reports.issuedLoans],
      ['Loan principal', amount(reports.loanPrincipal)],
      ['Posted deposits', reports.postedDeposits],
      ['Deposit amount', amount(reports.depositAmount)]
    ]) {
      const pair = element('div');
      pair.append(element('dt', title), element('dd', value ?? '—'));
      metrics.append(pair);
    }
    return metrics;
  }

  function heading(title, caption) {
    get('overview-title').textContent = title;
    get('overview-caption').textContent = caption;
    panel.hidden = false;
    const titleNode = get('question-title');
    if (titleNode.tagName === 'H1') {
      const smaller = element('h2', titleNode.textContent);
      smaller.id = titleNode.id;
      titleNode.replaceWith(smaller);
    }
  }

  let revision = 0;
  return async function load(context) {
    const id = ++revision;
    refresh.disabled = true;
    panel.setAttribute('aria-busy', 'true');
    message.hidden = true;
    refresh.onclick = () => load(context);
    try {
      const response = await workspace.request('/api/questions/overview');
      if (id !== revision) return;
      if (response.status === 204) {
        target.replaceChildren();
        panel.hidden = true;
        return;
      }
      if (!response.ok) throw new Error();
      const data = await response.json();
      if (id !== revision) return;
      if (data.role !== context.role || data.domainId !== context.domainId) throw new Error();
      const reports = data.reports;
      if (Array.isArray(reports.accounts) && Array.isArray(reports.loans)) {
        heading('My accounts and loans', 'Balances include accounts you hold jointly.');
        target.replaceChildren(personal(reports));
      } else if ('issuedLoans' in reports) {
        heading('Branch overview', 'All dates · Your assigned branch');
        target.replaceChildren(branch(reports));
      } else {
        target.replaceChildren();
        panel.hidden = true;
        return;
      }
      if (data.truncated) {
        message.textContent = 'Some records are hidden by the display limit. Ask a more specific question below.';
        message.hidden = false;
      }
      if (data.version !== context.version) {
        context.version = data.version;
        showContext(data.version, context.model);
      }
    } catch {
      if (id !== revision) return;
      target.replaceChildren();
      heading('Overview unavailable', 'Refresh to try again. You can still ask a question below.');
    } finally {
      if (id === revision) {
        refresh.disabled = false;
        panel.removeAttribute('aria-busy');
      }
    }
  };
})();
