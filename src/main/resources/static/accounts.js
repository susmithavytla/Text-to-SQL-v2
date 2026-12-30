'use strict';

(() => {
  const get = id => document.getElementById(id);
  const dialog = get('accounts-dialog');
  const form = get('account-form');
  const action = get('login-action');
  const username = get('account-name');
  const password = get('account-password');
  const access = get('access-option');
  const tenant = get('tenant-id');
  const target = get('scope-id');
  const save = get('save-account');
  const close = get('close-accounts');
  const status = get('account-status');
  const error = get('account-error');
  const hints = {
    create: 'Create a login for an existing subject or unit. Use the IDs from the selected domain.',
    password: 'Set a new password for a query user. They will need to sign in again.',
    disable: 'This user will lose access on their next request. You can enable their login again.',
    enable: 'Restore access for an existing query user. Their password and scope stay the same.'
  };
  let options = [];
  let loading;
  let saving = false;

  function showAction() {
    const create = action.value === 'create';
    const needsPassword = create || action.value === 'password';
    get('account-hint').textContent = hints[action.value];
    get('account-scope').hidden = get('account-scope').disabled = !create;
    get('password-fields').hidden = password.disabled = !needsPassword;
    save.textContent = action.selectedOptions[0].textContent;
    save.classList.toggle('danger', action.value === 'disable');
    save.disabled = saving || (create && !options.length);
    status.textContent = '';
    error.textContent = create && !options.length && !loading
      ? 'No approved roles available. Close and reopen to retry.' : '';
  }

  function clearScope() {
    tenant.value = target.value = '';
    const choice = options[access.value];
    get('scope-label').textContent = !choice ? 'Scope ID' :
      choice.scope === 'subject' ? 'Subject ID' : 'Unit ID';
  }

  get('manage-logins').addEventListener('click', async () => {
    form.reset();
    options = [];
    access.replaceChildren(new Option('Loading approved roles…', ''));
    const request = loading = new AbortController();
    const deadline = setTimeout(() => request.abort(), 15000);
    clearScope();
    showAction();
    dialog.showModal();
    try {
      const response = await workspace.request('/api/admin/access-options', {signal: request.signal});
      if (!response.ok) throw new Error();
      const rows = await response.json();
      if (request.signal.aborted) return;
      options = rows.filter(row => row.domainId && row.role && ['subject', 'unit'].includes(row.scope));
      access.replaceChildren(new Option('Choose a domain and role…', ''));
      options.forEach((item, index) => access.add(new Option(item.domainId + ' · ' + item.role, index)));
    } catch {
      if (loading === request && dialog.open) access.replaceChildren(new Option('Roles unavailable', ''));
    } finally {
      clearTimeout(deadline);
      if (loading === request && dialog.open) {
        loading = null;
        if (action.value === 'create') showAction();
      }
    }
  });

  close.addEventListener('click', () => dialog.close());
  dialog.addEventListener('cancel', event => { if (saving) event.preventDefault(); });
  dialog.addEventListener('close', () => {
    loading?.abort();
    form.reset();
  });
  access.addEventListener('change', clearScope);
  action.addEventListener('change', () => {
    password.value = '';
    showAction();
  });

  // Keep large PostgreSQL bigint identifiers exact, including IDs beyond JS safe integers.
  function idValue(input) {
    const id = BigInt(input.value);
    if (id < 1n || id > 9223372036854775807n) throw new RangeError();
    return id.toString();
  }

  function payload() {
    const name = username.value;
    const url = '/api/admin/users';
    if (action.value === 'create') {
      const {domainId, role, scope} = options[access.value];
      const fields = JSON.stringify({username: name, password: password.value, domainId, role});
      // Only canonical, positive integer literals and a fixed field name bypass JSON.stringify.
      const key = scope === 'subject' ? 'subjectId' : 'unitId';
      const ids = '"tenantId":' + idValue(tenant) + ',"' + key + '":' + idValue(target);
      return [url, fields.slice(0, -1) + ',' + ids + '}', 201];
    }
    const path = url + '/' + encodeURIComponent(name);
    if (action.value === 'password') {
      return [path + '/password', JSON.stringify({password: password.value}), 204];
    }
    return [path + '/status', JSON.stringify({enabled: action.value === 'enable'}), 204];
  }

  form.addEventListener('submit', async event => {
    event.preventDefault();
    if (saving || save.disabled) return;
    status.textContent = error.textContent = '';
    if (!password.disabled && (Array.from(password.value).length < 12 ||
        new TextEncoder().encode(password.value).length > 72 || !password.value.trim())) {
      error.textContent = 'Use a nonblank password of at least 12 characters and at most 72 UTF-8 bytes.';
      password.focus();
      return;
    }
    let request;
    try {
      request = payload();
    } catch {
      error.textContent = 'Choose a role and enter IDs between 1 and 9223372036854775807.';
      return;
    }
    const [path, body, expected] = request;
    const name = username.value;
    const success = {create: 'Login created', password: 'Password reset', disable: 'Login disabled', enable: 'Login enabled'};
    password.value = '';
    saving = get('account-fields').disabled = close.disabled = save.disabled = true;
    status.textContent = 'Saving…';
    try {
      const session = await adminSession;
      if (!session || name === session.username) {
        status.textContent = '';
        error.textContent = 'Use a query username. This form cannot manage the administrator login.';
        return;
      }
      const response = await workspace.request(path, {
        method: 'POST', headers: {'Content-Type': 'application/json'}, body,
        signal: AbortSignal.timeout(15000)
      });
      if (response.status !== expected) {
        const messages = {
          400: 'The request is incomplete or malformed. Check all required fields.',
          403: 'Access denied. Check your session and the approved role.',
          404: 'No matching login was found. Check the username.',
          409: 'This login already exists or conflicts with another account.',
          413: 'The login request exceeds 8 KiB.',
          422: action.value === 'create'
            ? 'Check the username and password rules. Confirm that the subject or unit exists in this tenant.'
            : 'Check the username, existing account scope and any new password.',
          503: 'The login service is unavailable. Check the account before retrying.'
        };
        status.textContent = '';
        error.textContent = messages[response.status] || 'Could not confirm this change. Check the account before retrying.';
        return;
      }
      status.textContent = success[action.value] + ' for ' + name + '.';
      username.value = access.value = '';
      clearScope();
    } catch {
      status.textContent = '';
      error.textContent = 'Could not confirm this change. Check the connection and account before retrying.';
    } finally {
      saving = get('account-fields').disabled = close.disabled = save.disabled = false;
    }
  });
})();
