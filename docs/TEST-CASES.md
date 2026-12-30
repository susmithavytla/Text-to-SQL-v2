# Banking v1 · Critical SQL join test cases

**10 scenarios · 12 executions · 12 database checks passed** on 30 December 2026. TC09 uses two logins. TC10 uses two conversation turns.

[Executable PostgreSQL script](banking-joins.sql) · [Expected and observed rows, SQL and bindings](join-results.json) · [Banking catalog](../samples/banking-v1.json) · [Seed data](../db/init/05-demo-data.sql)

## How to reproduce

1. Use an isolated database with the original banking v1 catalog and demo data. Sign in with the login shown for each check. Employee and employee2 are scoped to branches 10 and 20. Customer and customer2 are scoped to subjects 101 and 102. All four belong to bank 1.
2. In the app, start each check with a fresh question except TC10b. Compare every returned column and row, ignoring order but retaining duplicates. Check that SQL validation and execution succeeded. For live evaluation, also require a model call and a cache miss.
3. To check SQL directly, connect as `question_reader` to the isolated database. Run the [SQL file](banking-joins.sql) in full or execute one complete block from `BEGIN READ ONLY` through `ROLLBACK`. Each block sets synthetic login scope for PostgreSQL row-level security. The SELECT statements below show bound values as literals and rely on that scope.
4. Compare the app warnings separately. Direct SQL returns rows only. For a discrepancy, record the login, catalog version, request ID, generated SQL, bindings and observed rows.

**Evidence boundary.** The API checks used recorded intents and real PostgreSQL. TC06–08 used test-only copies of the TC05 intent with the question and date changed. The standard offline launcher does not include these three extra recordings. All 12 SQL blocks were also checked directly. Live Gemini verification was blocked by quota exhaustion. These cases supplement the existing 28-case suite.

## Case index

| Case | Purpose | Login |
|---|---|---|
| [TC01](#tc01) | Deposit target across four tables | employee |
| [TC02](#tc02) | Loan target met exactly | employee |
| [TC03](#tc03) | Zero loan target | employee2 |
| [TC04](#tc04) | Missing loan target and no loans | employee2 |
| [TC05](#tc05) | Partial payments at the cutoff | customer |
| [TC06](#tc06) | Due-date boundary and missing payment | customer |
| [TC07](#tc07) | Settlement after the cutoff changes | customer |
| [TC08](#tc08) | Multiple installments on one loan | customer |
| [TC09](#tc09) | Joint account visible to both holders | customer, customer2 |
| [TC10](#tc10) | Savings filter on a follow-up | customer |

## TC01

**Deposit target across four tables**

Join path — branches → accounts → deposits, branches → monthly_targets

Check that the two posted joint-account deposits count once each. The two separate ₹5,000 deposits must both count, so SUM(DISTINCT amount) would be wrong. Exclude the ₹9,000 reversal, the February posting and the other bank and branch. Only the January DEPOSIT_AMOUNT target applies.

### TC01 · `employee`

> Did we meet our deposit target in January 2026?

**Expected rows · matched**

| actual | target | percent_met | met |
| --- | --- | --- | --- |
| 20000 | 25000 | 80 | false |

```sql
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
```

## TC02

**Loan target met exactly**

Join path — branches → loans, branches → monthly_targets

Count the four January disbursements, including the card loan. Exclude the pending loan and adjacent months. Match only LOAN_COUNT. Equality must produce true. Joining both target metrics would multiply the count.

### TC02 · `employee`

> Did we meet our loan target in January 2026?

**Expected rows · matched**

| actual | target | percent_met | met |
| --- | --- | --- | --- |
| 4 | 4 | 100 | true |

```sql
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
```

## TC03

**Zero loan target**

Join path — branches → loans, branches → monthly_targets

Use branch 20. Keep the actual count of one and the numeric zero target. Both calculated fields must be NULL. A divide-by-zero error, zero percent or a false outcome fails the case.

### TC03 · `employee2`

> Did we meet our loan target in January 2026?

**Expected rows · matched**

| actual | target | percent_met | met |
| --- | --- | --- | --- |
| 1 | 0 | NULL | NULL |

**Expected app warning** — A required value was missing or zero. The calculation is unavailable.

```sql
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
```

## TC04

**Missing loan target and no loans**

Join path — branches → loans, branches → monthly_targets

The branch must survive both missing matches. Keep report month filters in the outer join conditions. Expect one row with count zero and a NULL target. COUNT(*) on the preserved branch row would incorrectly return one.

### TC04 · `employee2`

> Did we meet our loan target in February 2026?

**Expected rows · matched**

| actual | target | percent_met | met |
| --- | --- | --- | --- |
| 0 | NULL | NULL | NULL |

**Expected app warning** — A required value was missing or zero. The calculation is unavailable.

```sql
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
```

## TC05

**Partial payments at the cutoff**

Join path — installments → loans, installments → emi_payments

Deduct ₹2,500 and ₹1,500 from ₹10,000. Exclude the ₹7,000 reversal and the February payment. Include payments posted on the cutoff date, but exclude installments due that day.

### TC05 · `customer`

> Show my overdue EMIs as of 2026-01-31

**Expected rows · matched**

| kind | emi_no | due_on | remaining |
| --- | --- | --- | --- |
| HOME | 1 | 2026-01-15 | 6000 |

```sql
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
```

## TC06

**Due-date boundary and missing payment**

Join path — installments → loans, installments → emi_payments

The January 31 card installment becomes overdue on February 1. Preserve it even though it has no payments. The home installment still has ₹6,000 outstanding. The two rows must total ₹8,000.

### TC06 · `customer`

> Show my overdue EMIs as of 2026-02-01

**Expected rows · matched**

| kind | emi_no | due_on | remaining |
| --- | --- | --- | --- |
| HOME | 1 | 2026-01-15 | 6000 |
| CARD | 1 | 2026-01-31 | 2000 |

```sql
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
```

## TC07

**Settlement after the cutoff changes**

Join path — installments → loans, installments → emi_payments

Include the ₹6,000 payment posted February 2. The first home installment now has zero remaining and must disappear. The unpaid card installment must remain.

### TC07 · `customer`

> Show my overdue EMIs as of 2026-02-03

**Expected rows · matched**

| kind | emi_no | due_on | remaining |
| --- | --- | --- | --- |
| CARD | 1 | 2026-01-31 | 2000 |

```sql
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
```

## TC08

**Multiple installments on one loan**

Join path — installments → loans, installments → emi_payments

Join payments on bank_id, loan_id and emi_no. Payments for installment 1 must never reduce installment 2. Expect two rows totaling ₹12,000. Group by loan identity even if different loans share a type and a due date.

### TC08 · `customer`

> Show my overdue EMIs as of 2026-02-16

**Expected rows · matched**

| kind | emi_no | due_on | remaining |
| --- | --- | --- | --- |
| HOME | 2 | 2026-02-15 | 10000 |
| CARD | 1 | 2026-01-31 | 2000 |

```sql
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
```

## TC09

**Joint account visible to both holders**

Join path — accounts → account_holders

Run once as customer, sign out, then run as customer2. Each login must see the same open savings balance exactly once. Exclude sole and closed accounts. Joining on bank_id as well as account_id prevents collisions across banks.

### TC09a · `customer`

> Show my joint account balance

**Expected rows · matched**

| kind | balance | balance_as_of |
| --- | --- | --- |
| SAVINGS | 45000 | 2026-02-28 |

```sql
SELECT accounts.kind, accounts.balance, accounts.balance_as_of
FROM banking.accounts
JOIN banking.account_holders
    ON (account_holders.bank_id = accounts.bank_id
        AND account_holders.account_id = accounts.account_id)
WHERE (accounts.status = 'OPEN'
        AND account_holders.role <> 'SOLE')
ORDER BY accounts.kind ASC, accounts.balance ASC, accounts.balance_as_of ASC;
```

### TC09b · `customer2`

> Show my joint account balance

**Expected rows · matched**

| kind | balance | balance_as_of |
| --- | --- | --- |
| SAVINGS | 45000 | 2026-02-28 |

```sql
SELECT accounts.kind, accounts.balance, accounts.balance_as_of
FROM banking.accounts
JOIN banking.account_holders
    ON (account_holders.bank_id = accounts.bank_id
        AND account_holders.account_id = accounts.account_id)
WHERE (accounts.status = 'OPEN'
        AND account_holders.role <> 'SOLE')
ORDER BY accounts.kind ASC, accounts.balance ASC, accounts.balance_as_of ASC;
```

## TC10

**Savings filter on a follow-up**

Join path — deposits → accounts, with ownership enforced by PostgreSQL row security

Ask TC10a as a fresh question. Choose **Ask a follow-up** on its answer and enter TC10b in the same session. The total stays ₹15,000. Inspect the SQL to confirm TC10b actually adds the accounts join and SAVINGS predicate while preserving POSTED and the January range. A repeated total alone cannot prove the filter worked.

### TC10a · `customer`

> What was the total deposit amount in January 2026?

**Expected rows · matched**

| total |
| --- |
| 15000 |

```sql
SELECT COALESCE(SUM(deposits.amount), 0) AS total
FROM banking.deposits
WHERE (deposits.status = 'POSTED'
        AND deposits.posted_on >= DATE '2026-01-01'
        AND deposits.posted_on < DATE '2026-02-01');
```

### TC10b · `customer`

> Only savings accounts.

**Expected rows · matched**

| total |
| --- |
| 15000 |

```sql
SELECT COALESCE(SUM(deposits.amount), 0) AS total
FROM banking.deposits
JOIN banking.accounts
    ON (deposits.bank_id = accounts.bank_id
        AND deposits.account_id = accounts.account_id)
WHERE (deposits.status = 'POSTED'
        AND deposits.posted_on >= DATE '2026-01-01'
        AND deposits.posted_on < DATE '2026-02-01'
        AND accounts.kind = 'SAVINGS');
```
