-- Retail banking demo / PostgreSQL 17
-- Run once in a fresh database. Supply bank-local IDs when importing the fixture.
-- All monetary fields use INR. The live login directory is created in 08-identities.sql.
BEGIN;

CREATE SCHEMA banking;
CREATE SCHEMA bank_auth;
REVOKE ALL ON SCHEMA bank_auth FROM PUBLIC;
SET LOCAL search_path = banking, pg_catalog;

CREATE TABLE banks (
    bank_id bigint PRIMARY KEY,
    name text NOT NULL
);

CREATE TABLE branches (
    bank_id bigint NOT NULL REFERENCES banks (bank_id),
    branch_id bigint NOT NULL,
    name text NOT NULL,
    PRIMARY KEY (bank_id, branch_id)
);

CREATE TABLE customers (
    bank_id bigint NOT NULL REFERENCES banks (bank_id),
    customer_id bigint NOT NULL,
    name text NOT NULL,
    PRIMARY KEY (bank_id, customer_id)
);

-- Legacy banking example, retained for compatibility with existing volumes.
-- It remains empty and inaccessible to the reporting and authentication roles.
CREATE TABLE bank_auth.app_users (
    bank_id bigint NOT NULL REFERENCES banks (bank_id),
    user_id bigint NOT NULL,
    username text NOT NULL CHECK (btrim(username) <> ''),
    password_hash text NOT NULL CHECK (btrim(password_hash) <> ''),
    role text NOT NULL,
    customer_id bigint,
    branch_id bigint,
    enabled boolean NOT NULL DEFAULT true,
    PRIMARY KEY (bank_id, user_id),
    UNIQUE (bank_id, username),
    UNIQUE (bank_id, customer_id),
    FOREIGN KEY (bank_id, customer_id) REFERENCES customers (bank_id, customer_id),
    FOREIGN KEY (bank_id, branch_id) REFERENCES branches (bank_id, branch_id),
    CHECK (
        (role = 'CUSTOMER' AND customer_id IS NOT NULL AND branch_id IS NULL)
        OR (role = 'EMPLOYEE' AND branch_id IS NOT NULL AND customer_id IS NULL)
        OR (role = 'ADMIN' AND customer_id IS NULL AND branch_id IS NULL)
    )
);

-- Each account has a single current balance snapshot, regardless of holder count.
-- FIXED_DEPOSIT and RECURRING_DEPOSIT are account products, distinct from cash inflows.
CREATE TABLE accounts (
    bank_id bigint NOT NULL,
    account_id bigint NOT NULL,
    branch_id bigint NOT NULL,
    kind text NOT NULL CHECK (kind IN ('SAVINGS','CURRENT','FIXED_DEPOSIT','RECURRING_DEPOSIT')),
    status text NOT NULL CHECK (status IN ('OPEN','CLOSED')),
    opened_on date NOT NULL,
    balance numeric(18,2) NOT NULL,
    balance_as_of date NOT NULL,
    matures_on date,
    annual_rate_pct numeric(7,4),
    monthly_contribution numeric(18,2),
    PRIMARY KEY (bank_id, account_id),
    FOREIGN KEY (bank_id, branch_id) REFERENCES branches (bank_id, branch_id),
    CHECK (balance_as_of >= opened_on),
    CHECK (matures_on IS NULL OR matures_on > opened_on),
    CHECK (annual_rate_pct IS NULL OR annual_rate_pct BETWEEN 0 AND 100),
    CHECK (
        (kind IN ('SAVINGS','CURRENT') AND matures_on IS NULL AND annual_rate_pct IS NULL)
        OR (kind IN ('FIXED_DEPOSIT','RECURRING_DEPOSIT')
            AND matures_on IS NOT NULL AND annual_rate_pct IS NOT NULL)
    ),
    CHECK (
        (kind = 'RECURRING_DEPOSIT' AND monthly_contribution IS NOT NULL AND monthly_contribution > 0)
        OR (kind <> 'RECURRING_DEPOSIT' AND monthly_contribution IS NULL)
    )
);

-- The loading service must create the holder set with its account in one transaction.
-- A sole account has one SOLE. A joint account has one PRIMARY and one or more JOINT rows.
CREATE TABLE account_holders (
    bank_id bigint NOT NULL,
    account_id bigint NOT NULL,
    customer_id bigint NOT NULL,
    role text NOT NULL CHECK (role IN ('SOLE','PRIMARY','JOINT')),
    PRIMARY KEY (bank_id, account_id, customer_id),
    FOREIGN KEY (bank_id, account_id) REFERENCES accounts (bank_id, account_id),
    FOREIGN KEY (bank_id, customer_id) REFERENCES customers (bank_id, customer_id)
);
CREATE UNIQUE INDEX one_lead_per_account
    ON account_holders (bank_id, account_id) WHERE role IN ('SOLE','PRIMARY');
CREATE INDEX holders_by_customer ON account_holders (bank_id, customer_id, account_id);

-- One row per incoming deposit. A reversed posting is excluded from branch totals.
CREATE TABLE deposits (
    bank_id bigint NOT NULL,
    deposit_id bigint NOT NULL,
    account_id bigint NOT NULL,
    posted_on date NOT NULL,
    amount numeric(18,2) NOT NULL CHECK (amount > 0),
    status text NOT NULL CHECK (status IN ('POSTED','REVERSED')),
    PRIMARY KEY (bank_id, deposit_id),
    FOREIGN KEY (bank_id, account_id) REFERENCES accounts (bank_id, account_id)
);

-- payment_account_id is the optional default payment account.
-- The three-column reference proves that the cardholder is one of its holders.
CREATE TABLE cards (
    bank_id bigint NOT NULL,
    card_id bigint NOT NULL,
    customer_id bigint NOT NULL,
    branch_id bigint NOT NULL,
    last4 varchar(4) NOT NULL CHECK (last4 ~ '^[0-9]{4}$'),
    payment_account_id bigint,
    PRIMARY KEY (bank_id, card_id),
    UNIQUE (bank_id, card_id, customer_id),
    FOREIGN KEY (bank_id, customer_id) REFERENCES customers (bank_id, customer_id),
    FOREIGN KEY (bank_id, branch_id) REFERENCES branches (bank_id, branch_id),
    FOREIGN KEY (bank_id, payment_account_id, customer_id)
        REFERENCES account_holders (bank_id, account_id, customer_id)
);

CREATE TABLE card_payments (
    bank_id bigint NOT NULL,
    payment_id bigint NOT NULL,
    card_id bigint NOT NULL,
    posted_on date NOT NULL,
    amount numeric(18,2) NOT NULL CHECK (amount > 0),
    status text NOT NULL CHECK (status IN ('POSTED','REVERSED')),
    PRIMARY KEY (bank_id, payment_id),
    FOREIGN KEY (bank_id, card_id) REFERENCES cards (bank_id, card_id)
);

-- Each loan has one borrower. A loan on a card must belong to that card's owner.
CREATE TABLE loans (
    bank_id bigint NOT NULL,
    loan_id bigint NOT NULL,
    branch_id bigint NOT NULL,
    borrower_id bigint NOT NULL,
    kind text NOT NULL CHECK (kind IN ('HOME','PERSONAL','AUTO','CARD')),
    card_id bigint,
    disbursed_on date,
    principal numeric(18,2) NOT NULL CHECK (principal > 0),
    PRIMARY KEY (bank_id, loan_id),
    FOREIGN KEY (bank_id, branch_id) REFERENCES branches (bank_id, branch_id),
    FOREIGN KEY (bank_id, borrower_id) REFERENCES customers (bank_id, customer_id),
    FOREIGN KEY (bank_id, card_id, borrower_id) REFERENCES cards (bank_id, card_id, customer_id),
    CHECK ((kind = 'CARD') = (card_id IS NOT NULL))
);

CREATE TABLE installments (
    bank_id bigint NOT NULL,
    loan_id bigint NOT NULL,
    emi_no integer NOT NULL CHECK (emi_no > 0),
    due_on date NOT NULL,
    amount_due numeric(18,2) NOT NULL CHECK (amount_due > 0),
    PRIMARY KEY (bank_id, loan_id, emi_no),
    FOREIGN KEY (bank_id, loan_id) REFERENCES loans (bank_id, loan_id)
);

-- Each payment row is an amount allocated to one scheduled installment.
CREATE TABLE emi_payments (
    bank_id bigint NOT NULL,
    payment_id bigint NOT NULL,
    loan_id bigint NOT NULL,
    emi_no integer NOT NULL,
    posted_on date NOT NULL,
    amount numeric(18,2) NOT NULL CHECK (amount > 0),
    status text NOT NULL CHECK (status IN ('POSTED','REVERSED')),
    PRIMARY KEY (bank_id, payment_id),
    FOREIGN KEY (bank_id, loan_id, emi_no)
        REFERENCES installments (bank_id, loan_id, emi_no)
);

CREATE TABLE monthly_targets (
    bank_id bigint NOT NULL,
    branch_id bigint NOT NULL,
    month_start date NOT NULL CHECK (EXTRACT(DAY FROM month_start) = 1),
    metric text NOT NULL CHECK (metric IN ('LOAN_COUNT','DEPOSIT_AMOUNT')),
    target numeric(18,2) NOT NULL CHECK (target >= 0),
    PRIMARY KEY (bank_id, branch_id, month_start, metric),
    FOREIGN KEY (bank_id, branch_id) REFERENCES branches (bank_id, branch_id),
    CHECK (metric <> 'LOAN_COUNT' OR target = trunc(target))
);

COMMIT;
