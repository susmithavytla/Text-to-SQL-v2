-- PostgreSQL, banking v1 synthetic fixtures only. Connect as question_reader.
-- Run each block as a whole. The role check prevents unscoped owner reads.

-- TC01 | employee | Did we meet our deposit target in January 2026?
-- Expected rows: [[20000.0, 25000.0, 80.0, false]]
BEGIN READ ONLY;
DO $$ BEGIN
    IF current_user <> 'question_reader' OR NOT current_setting('row_security')::boolean THEN
        RAISE EXCEPTION 'Connect as question_reader with row security enabled';
    END IF;
END $$;
SET LOCAL app.role = 'EMPLOYEE';
SET LOCAL app.tenant = '1';
SET LOCAL app.subject = '';
SET LOCAL app.unit = '10';
SET LOCAL statement_timeout = '2s';

SELECT COALESCE(SUM(deposits.amount), 0) AS actual,
       monthly_targets.target AS target,
       CASE WHEN monthly_targets.target > 0
           THEN ROUND(100.0 * COALESCE(SUM(deposits.amount), 0) / monthly_targets.target, 2) END AS percent_met,
       CASE WHEN monthly_targets.target > 0
           THEN COALESCE(SUM(deposits.amount), 0) >= monthly_targets.target END AS met
FROM banking.branches
LEFT OUTER JOIN banking.accounts
    ON (accounts.bank_id = branches.bank_id
        AND accounts.branch_id = branches.branch_id)
LEFT OUTER JOIN banking.deposits
    ON (deposits.bank_id = accounts.bank_id
        AND deposits.account_id = accounts.account_id
        AND deposits.status = 'POSTED'
        AND deposits.posted_on >= DATE '2026-01-01'
        AND deposits.posted_on < DATE '2026-02-01')
LEFT OUTER JOIN banking.monthly_targets
    ON (monthly_targets.bank_id = branches.bank_id
        AND monthly_targets.branch_id = branches.branch_id
        AND monthly_targets.month_start = DATE '2026-01-01'
        AND monthly_targets.metric = 'DEPOSIT_AMOUNT')
GROUP BY monthly_targets.target;
ROLLBACK;

-- TC02 | employee | Did we meet our loan target in January 2026?
-- Expected rows: [[4, 4.0, 100.0, true]]
BEGIN READ ONLY;
DO $$ BEGIN
    IF current_user <> 'question_reader' OR NOT current_setting('row_security')::boolean THEN
        RAISE EXCEPTION 'Connect as question_reader with row security enabled';
    END IF;
END $$;
SET LOCAL app.role = 'EMPLOYEE';
SET LOCAL app.tenant = '1';
SET LOCAL app.subject = '';
SET LOCAL app.unit = '10';
SET LOCAL statement_timeout = '2s';

SELECT count(loans.disbursed_on) AS actual,
       monthly_targets.target AS target,
       CASE WHEN monthly_targets.target > 0
           THEN ROUND(100.0 * count(loans.disbursed_on) / monthly_targets.target, 2) END AS percent_met,
       CASE WHEN monthly_targets.target > 0
           THEN count(loans.disbursed_on) >= monthly_targets.target END AS met
FROM banking.branches
LEFT OUTER JOIN banking.loans
    ON (loans.bank_id = branches.bank_id
        AND loans.branch_id = branches.branch_id
        AND loans.disbursed_on IS NOT NULL
        AND loans.disbursed_on >= DATE '2026-01-01'
        AND loans.disbursed_on < DATE '2026-02-01')
LEFT OUTER JOIN banking.monthly_targets
    ON (monthly_targets.bank_id = branches.bank_id
        AND monthly_targets.branch_id = branches.branch_id
        AND monthly_targets.month_start = DATE '2026-01-01'
        AND monthly_targets.metric = 'LOAN_COUNT')
GROUP BY monthly_targets.target;
ROLLBACK;

-- TC03 | employee2 | Did we meet our loan target in January 2026?
-- Expected rows: [[1, 0.0, null, null]]
BEGIN READ ONLY;
DO $$ BEGIN
    IF current_user <> 'question_reader' OR NOT current_setting('row_security')::boolean THEN
        RAISE EXCEPTION 'Connect as question_reader with row security enabled';
    END IF;
END $$;
SET LOCAL app.role = 'EMPLOYEE';
SET LOCAL app.tenant = '1';
SET LOCAL app.subject = '';
SET LOCAL app.unit = '20';
SET LOCAL statement_timeout = '2s';

SELECT count(loans.disbursed_on) AS actual,
       monthly_targets.target AS target,
       CASE WHEN monthly_targets.target > 0
           THEN ROUND(100.0 * count(loans.disbursed_on) / monthly_targets.target, 2) END AS percent_met,
       CASE WHEN monthly_targets.target > 0
           THEN count(loans.disbursed_on) >= monthly_targets.target END AS met
FROM banking.branches
LEFT OUTER JOIN banking.loans
    ON (loans.bank_id = branches.bank_id
        AND loans.branch_id = branches.branch_id
        AND loans.disbursed_on IS NOT NULL
        AND loans.disbursed_on >= DATE '2026-01-01'
        AND loans.disbursed_on < DATE '2026-02-01')
LEFT OUTER JOIN banking.monthly_targets
    ON (monthly_targets.bank_id = branches.bank_id
        AND monthly_targets.branch_id = branches.branch_id
        AND monthly_targets.month_start = DATE '2026-01-01'
        AND monthly_targets.metric = 'LOAN_COUNT')
GROUP BY monthly_targets.target;
ROLLBACK;

-- TC04 | employee2 | Did we meet our loan target in February 2026?
-- Expected rows: [[0, null, null, null]]
BEGIN READ ONLY;
DO $$ BEGIN
    IF current_user <> 'question_reader' OR NOT current_setting('row_security')::boolean THEN
        RAISE EXCEPTION 'Connect as question_reader with row security enabled';
    END IF;
END $$;
SET LOCAL app.role = 'EMPLOYEE';
SET LOCAL app.tenant = '1';
SET LOCAL app.subject = '';
SET LOCAL app.unit = '20';
SET LOCAL statement_timeout = '2s';

SELECT count(loans.disbursed_on) AS actual,
       monthly_targets.target AS target,
       CASE WHEN monthly_targets.target > 0
           THEN ROUND(100.0 * count(loans.disbursed_on) / monthly_targets.target, 2) END AS percent_met,
       CASE WHEN monthly_targets.target > 0
           THEN count(loans.disbursed_on) >= monthly_targets.target END AS met
FROM banking.branches
LEFT OUTER JOIN banking.loans
    ON (loans.bank_id = branches.bank_id
        AND loans.branch_id = branches.branch_id
        AND loans.disbursed_on IS NOT NULL
        AND loans.disbursed_on >= DATE '2026-02-01'
        AND loans.disbursed_on < DATE '2026-03-01')
LEFT OUTER JOIN banking.monthly_targets
    ON (monthly_targets.bank_id = branches.bank_id
        AND monthly_targets.branch_id = branches.branch_id
        AND monthly_targets.month_start = DATE '2026-02-01'
        AND monthly_targets.metric = 'LOAN_COUNT')
GROUP BY monthly_targets.target;
ROLLBACK;

-- TC05 | customer | Show my overdue EMIs as of 2026-01-31
-- Expected rows: [["HOME", 1, "2026-01-15", 6000.0]]
BEGIN READ ONLY;
DO $$ BEGIN
    IF current_user <> 'question_reader' OR NOT current_setting('row_security')::boolean THEN
        RAISE EXCEPTION 'Connect as question_reader with row security enabled';
    END IF;
END $$;
SET LOCAL app.role = 'CUSTOMER';
SET LOCAL app.tenant = '1';
SET LOCAL app.subject = '101';
SET LOCAL app.unit = '';
SET LOCAL statement_timeout = '2s';

SELECT loans.kind, installments.emi_no, installments.due_on, GREATEST(installments.amount_due - COALESCE(SUM(emi_payments.amount), 0), 0) AS remaining
FROM banking.installments
JOIN banking.loans
    ON (installments.bank_id = loans.bank_id
        AND installments.loan_id = loans.loan_id)
LEFT OUTER JOIN banking.emi_payments
    ON (emi_payments.bank_id = installments.bank_id
        AND emi_payments.loan_id = installments.loan_id
        AND emi_payments.emi_no = installments.emi_no
        AND emi_payments.status = 'POSTED'
        AND emi_payments.posted_on <= DATE '2026-01-31')
WHERE installments.due_on < DATE '2026-01-31'
GROUP BY loans.kind, installments.emi_no, installments.due_on, installments.amount_due, installments.bank_id, installments.loan_id
HAVING GREATEST(installments.amount_due - COALESCE(SUM(emi_payments.amount), 0), 0) > 0
ORDER BY loans.kind ASC, installments.emi_no ASC, installments.due_on ASC;
ROLLBACK;

-- TC06 | customer | Show my overdue EMIs as of 2026-02-01
-- Expected rows: [["CARD", 1, "2026-01-31", 2000.0], ["HOME", 1, "2026-01-15", 6000.0]]
BEGIN READ ONLY;
DO $$ BEGIN
    IF current_user <> 'question_reader' OR NOT current_setting('row_security')::boolean THEN
        RAISE EXCEPTION 'Connect as question_reader with row security enabled';
    END IF;
END $$;
SET LOCAL app.role = 'CUSTOMER';
SET LOCAL app.tenant = '1';
SET LOCAL app.subject = '101';
SET LOCAL app.unit = '';
SET LOCAL statement_timeout = '2s';

SELECT loans.kind, installments.emi_no, installments.due_on, GREATEST(installments.amount_due - COALESCE(SUM(emi_payments.amount), 0), 0) AS remaining
FROM banking.installments
JOIN banking.loans
    ON (installments.bank_id = loans.bank_id
        AND installments.loan_id = loans.loan_id)
LEFT OUTER JOIN banking.emi_payments
    ON (emi_payments.bank_id = installments.bank_id
        AND emi_payments.loan_id = installments.loan_id
        AND emi_payments.emi_no = installments.emi_no
        AND emi_payments.status = 'POSTED'
        AND emi_payments.posted_on <= DATE '2026-02-01')
WHERE installments.due_on < DATE '2026-02-01'
GROUP BY loans.kind, installments.emi_no, installments.due_on, installments.amount_due, installments.bank_id, installments.loan_id
HAVING GREATEST(installments.amount_due - COALESCE(SUM(emi_payments.amount), 0), 0) > 0
ORDER BY loans.kind ASC, installments.emi_no ASC, installments.due_on ASC;
ROLLBACK;

-- TC07 | customer | Show my overdue EMIs as of 2026-02-03
-- Expected rows: [["CARD", 1, "2026-01-31", 2000.0]]
BEGIN READ ONLY;
DO $$ BEGIN
    IF current_user <> 'question_reader' OR NOT current_setting('row_security')::boolean THEN
        RAISE EXCEPTION 'Connect as question_reader with row security enabled';
    END IF;
END $$;
SET LOCAL app.role = 'CUSTOMER';
SET LOCAL app.tenant = '1';
SET LOCAL app.subject = '101';
SET LOCAL app.unit = '';
SET LOCAL statement_timeout = '2s';

SELECT loans.kind, installments.emi_no, installments.due_on, GREATEST(installments.amount_due - COALESCE(SUM(emi_payments.amount), 0), 0) AS remaining
FROM banking.installments
JOIN banking.loans
    ON (installments.bank_id = loans.bank_id
        AND installments.loan_id = loans.loan_id)
LEFT OUTER JOIN banking.emi_payments
    ON (emi_payments.bank_id = installments.bank_id
        AND emi_payments.loan_id = installments.loan_id
        AND emi_payments.emi_no = installments.emi_no
        AND emi_payments.status = 'POSTED'
        AND emi_payments.posted_on <= DATE '2026-02-03')
WHERE installments.due_on < DATE '2026-02-03'
GROUP BY loans.kind, installments.emi_no, installments.due_on, installments.amount_due, installments.bank_id, installments.loan_id
HAVING GREATEST(installments.amount_due - COALESCE(SUM(emi_payments.amount), 0), 0) > 0
ORDER BY loans.kind ASC, installments.emi_no ASC, installments.due_on ASC;
ROLLBACK;

-- TC08 | customer | Show my overdue EMIs as of 2026-02-16
-- Expected rows: [["CARD", 1, "2026-01-31", 2000.0], ["HOME", 2, "2026-02-15", 10000.0]]
BEGIN READ ONLY;
DO $$ BEGIN
    IF current_user <> 'question_reader' OR NOT current_setting('row_security')::boolean THEN
        RAISE EXCEPTION 'Connect as question_reader with row security enabled';
    END IF;
END $$;
SET LOCAL app.role = 'CUSTOMER';
SET LOCAL app.tenant = '1';
SET LOCAL app.subject = '101';
SET LOCAL app.unit = '';
SET LOCAL statement_timeout = '2s';

SELECT loans.kind, installments.emi_no, installments.due_on, GREATEST(installments.amount_due - COALESCE(SUM(emi_payments.amount), 0), 0) AS remaining
FROM banking.installments
JOIN banking.loans
    ON (installments.bank_id = loans.bank_id
        AND installments.loan_id = loans.loan_id)
LEFT OUTER JOIN banking.emi_payments
    ON (emi_payments.bank_id = installments.bank_id
        AND emi_payments.loan_id = installments.loan_id
        AND emi_payments.emi_no = installments.emi_no
        AND emi_payments.status = 'POSTED'
        AND emi_payments.posted_on <= DATE '2026-02-16')
WHERE installments.due_on < DATE '2026-02-16'
GROUP BY loans.kind, installments.emi_no, installments.due_on, installments.amount_due, installments.bank_id, installments.loan_id
HAVING GREATEST(installments.amount_due - COALESCE(SUM(emi_payments.amount), 0), 0) > 0
ORDER BY loans.kind ASC, installments.emi_no ASC, installments.due_on ASC;
ROLLBACK;

-- TC09a | customer | Show my joint account balance
-- Expected rows: [["SAVINGS", 45000.0, "2026-02-28"]]
BEGIN READ ONLY;
DO $$ BEGIN
    IF current_user <> 'question_reader' OR NOT current_setting('row_security')::boolean THEN
        RAISE EXCEPTION 'Connect as question_reader with row security enabled';
    END IF;
END $$;
SET LOCAL app.role = 'CUSTOMER';
SET LOCAL app.tenant = '1';
SET LOCAL app.subject = '101';
SET LOCAL app.unit = '';
SET LOCAL statement_timeout = '2s';

SELECT accounts.kind, accounts.balance, accounts.balance_as_of
FROM banking.accounts
JOIN banking.account_holders
    ON (account_holders.bank_id = accounts.bank_id
        AND account_holders.account_id = accounts.account_id)
WHERE (accounts.status = 'OPEN'
        AND account_holders.role <> 'SOLE')
ORDER BY accounts.kind ASC, accounts.balance ASC, accounts.balance_as_of ASC;
ROLLBACK;

-- TC09b | customer2 | Show my joint account balance
-- Expected rows: [["SAVINGS", 45000.0, "2026-02-28"]]
BEGIN READ ONLY;
DO $$ BEGIN
    IF current_user <> 'question_reader' OR NOT current_setting('row_security')::boolean THEN
        RAISE EXCEPTION 'Connect as question_reader with row security enabled';
    END IF;
END $$;
SET LOCAL app.role = 'CUSTOMER';
SET LOCAL app.tenant = '1';
SET LOCAL app.subject = '102';
SET LOCAL app.unit = '';
SET LOCAL statement_timeout = '2s';

SELECT accounts.kind, accounts.balance, accounts.balance_as_of
FROM banking.accounts
JOIN banking.account_holders
    ON (account_holders.bank_id = accounts.bank_id
        AND account_holders.account_id = accounts.account_id)
WHERE (accounts.status = 'OPEN'
        AND account_holders.role <> 'SOLE')
ORDER BY accounts.kind ASC, accounts.balance ASC, accounts.balance_as_of ASC;
ROLLBACK;

-- TC10a | customer | What was the total deposit amount in January 2026?
-- Expected rows: [[15000.0]]
BEGIN READ ONLY;
DO $$ BEGIN
    IF current_user <> 'question_reader' OR NOT current_setting('row_security')::boolean THEN
        RAISE EXCEPTION 'Connect as question_reader with row security enabled';
    END IF;
END $$;
SET LOCAL app.role = 'CUSTOMER';
SET LOCAL app.tenant = '1';
SET LOCAL app.subject = '101';
SET LOCAL app.unit = '';
SET LOCAL statement_timeout = '2s';

SELECT COALESCE(SUM(deposits.amount), 0) AS total
FROM banking.deposits
WHERE (deposits.status = 'POSTED'
        AND deposits.posted_on >= DATE '2026-01-01'
        AND deposits.posted_on < DATE '2026-02-01');
ROLLBACK;

-- TC10b | customer | Only savings accounts.
-- Expected rows: [[15000.0]]
BEGIN READ ONLY;
DO $$ BEGIN
    IF current_user <> 'question_reader' OR NOT current_setting('row_security')::boolean THEN
        RAISE EXCEPTION 'Connect as question_reader with row security enabled';
    END IF;
END $$;
SET LOCAL app.role = 'CUSTOMER';
SET LOCAL app.tenant = '1';
SET LOCAL app.subject = '101';
SET LOCAL app.unit = '';
SET LOCAL statement_timeout = '2s';

SELECT COALESCE(SUM(deposits.amount), 0) AS total
FROM banking.deposits
JOIN banking.accounts
    ON (deposits.bank_id = accounts.bank_id
        AND deposits.account_id = accounts.account_id)
WHERE (deposits.status = 'POSTED'
        AND deposits.posted_on >= DATE '2026-01-01'
        AND deposits.posted_on < DATE '2026-02-01'
        AND accounts.kind = 'SAVINGS');
ROLLBACK;
