-- Separate reporting principal. The app sets these four trusted values in a
-- read-only transaction. No policy matches a missing role, tenant or owner.
-- The SQL validator also enforces column, operation and grouping permissions.
\getenv reader_password QUERY_DB_PASSWORD
BEGIN;
CREATE ROLE question_reader LOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE NOINHERIT NOBYPASSRLS
    PASSWORD :'reader_password';
ALTER ROLE question_reader SET default_transaction_read_only = on;
ALTER ROLE question_reader SET statement_timeout = '2s';
ALTER ROLE question_reader SET search_path = pg_catalog;
GRANT USAGE ON SCHEMA banking, travel TO question_reader;
-- Join keys remain available to the SQL compiler. No access to identity names,
-- card digits, the credential schema, or the platform tables.
GRANT SELECT (bank_id, customer_id) ON banking.customers TO question_reader;
GRANT SELECT (bank_id, branch_id) ON banking.branches TO question_reader;
GRANT SELECT (bank_id, card_id, customer_id, branch_id, payment_account_id) ON banking.cards TO question_reader;
GRANT SELECT (org_key, traveler_no) ON travel.travelers TO question_reader;
GRANT SELECT ON banking.loans, banking.installments, banking.emi_payments,
    banking.card_payments, banking.accounts, banking.account_holders,
    banking.deposits, banking.monthly_targets, travel.bookings TO question_reader;

ALTER TABLE banking.customers ENABLE ROW LEVEL SECURITY;
CREATE POLICY own_profile ON banking.customers FOR SELECT TO question_reader USING (
    bank_id = NULLIF(current_setting('app.tenant', true), '')::bigint
    AND current_setting('app.role', true) = 'CUSTOMER'
    AND customer_id = NULLIF(current_setting('app.subject', true), '')::bigint
);
ALTER TABLE banking.branches ENABLE ROW LEVEL SECURITY;
CREATE POLICY assigned_branch ON banking.branches FOR SELECT TO question_reader USING (
    bank_id = NULLIF(current_setting('app.tenant', true), '')::bigint
    AND current_setting('app.role', true) = 'EMPLOYEE'
    AND branch_id = NULLIF(current_setting('app.unit', true), '')::bigint
);
ALTER TABLE banking.monthly_targets ENABLE ROW LEVEL SECURITY;
CREATE POLICY branch_goals ON banking.monthly_targets FOR SELECT TO question_reader USING (
    bank_id = NULLIF(current_setting('app.tenant', true), '')::bigint
    AND current_setting('app.role', true) = 'EMPLOYEE'
    AND branch_id = NULLIF(current_setting('app.unit', true), '')::bigint
);

-- A co-holder can see the shared account, never the other holder's identity.
ALTER TABLE banking.account_holders ENABLE ROW LEVEL SECURITY;
CREATE POLICY own_membership ON banking.account_holders FOR SELECT TO question_reader USING (
    bank_id = NULLIF(current_setting('app.tenant', true), '')::bigint
    AND current_setting('app.role', true) = 'CUSTOMER'
    AND customer_id = NULLIF(current_setting('app.subject', true), '')::bigint
);
ALTER TABLE banking.accounts ENABLE ROW LEVEL SECURITY;
CREATE POLICY allowed_accounts ON banking.accounts FOR SELECT TO question_reader USING (
    bank_id = NULLIF(current_setting('app.tenant', true), '')::bigint AND (
        (current_setting('app.role', true) = 'CUSTOMER' AND EXISTS (
            SELECT 1 FROM banking.account_holders h
            WHERE (h.bank_id, h.account_id) = (accounts.bank_id, accounts.account_id)
              AND h.customer_id = NULLIF(current_setting('app.subject', true), '')::bigint
        )) OR
        (current_setting('app.role', true) = 'EMPLOYEE'
         AND branch_id = NULLIF(current_setting('app.unit', true), '')::bigint)
    )
);
-- The parent table's RLS policy supplies the account/branch scope. EXISTS
-- avoids duplicating an incoming deposit when there are two account holders.
ALTER TABLE banking.deposits ENABLE ROW LEVEL SECURITY;
CREATE POLICY allowed_deposits ON banking.deposits FOR SELECT TO question_reader USING (
    bank_id = NULLIF(current_setting('app.tenant', true), '')::bigint
    AND EXISTS (SELECT 1 FROM banking.accounts a
        WHERE (a.bank_id, a.account_id) = (deposits.bank_id, deposits.account_id))
);

-- Sharing a payment account does not confer access to another user's card.
ALTER TABLE banking.cards ENABLE ROW LEVEL SECURITY;
CREATE POLICY own_card ON banking.cards FOR SELECT TO question_reader USING (
    bank_id = NULLIF(current_setting('app.tenant', true), '')::bigint
    AND current_setting('app.role', true) = 'CUSTOMER'
    AND customer_id = NULLIF(current_setting('app.subject', true), '')::bigint
);
ALTER TABLE banking.card_payments ENABLE ROW LEVEL SECURITY;
CREATE POLICY own_card_payments ON banking.card_payments FOR SELECT TO question_reader USING (
    bank_id = NULLIF(current_setting('app.tenant', true), '')::bigint
    AND EXISTS (SELECT 1 FROM banking.cards c
        WHERE (c.bank_id, c.card_id) = (card_payments.bank_id, card_payments.card_id))
);
ALTER TABLE banking.loans ENABLE ROW LEVEL SECURITY;
CREATE POLICY borrower_or_branch ON banking.loans FOR SELECT TO question_reader USING (
    bank_id = NULLIF(current_setting('app.tenant', true), '')::bigint AND (
        (current_setting('app.role', true) = 'CUSTOMER'
         AND borrower_id = NULLIF(current_setting('app.subject', true), '')::bigint) OR
        (current_setting('app.role', true) = 'EMPLOYEE'
         AND branch_id = NULLIF(current_setting('app.unit', true), '')::bigint)
    )
);
ALTER TABLE banking.installments ENABLE ROW LEVEL SECURITY;
CREATE POLICY own_schedule ON banking.installments FOR SELECT TO question_reader USING (
    bank_id = NULLIF(current_setting('app.tenant', true), '')::bigint
    AND current_setting('app.role', true) = 'CUSTOMER'
    AND EXISTS (SELECT 1 FROM banking.loans l
        WHERE (l.bank_id, l.loan_id) = (installments.bank_id, installments.loan_id))
);
ALTER TABLE banking.emi_payments ENABLE ROW LEVEL SECURITY;
CREATE POLICY own_allocations ON banking.emi_payments FOR SELECT TO question_reader USING (
    bank_id = NULLIF(current_setting('app.tenant', true), '')::bigint
    AND current_setting('app.role', true) = 'CUSTOMER'
    AND EXISTS (SELECT 1 FROM banking.installments i
        WHERE (i.bank_id, i.loan_id, i.emi_no) = (emi_payments.bank_id, emi_payments.loan_id, emi_payments.emi_no))
);

ALTER TABLE travel.travelers ENABLE ROW LEVEL SECURITY;
CREATE POLICY own_traveler ON travel.travelers FOR SELECT TO question_reader USING (
    org_key = NULLIF(current_setting('app.tenant', true), '')::bigint
    AND current_setting('app.role', true) = 'TRAVELER'
    AND traveler_no = NULLIF(current_setting('app.subject', true), '')::bigint
);
ALTER TABLE travel.bookings ENABLE ROW LEVEL SECURITY;
CREATE POLICY own_bookings ON travel.bookings FOR SELECT TO question_reader USING (
    org_key = NULLIF(current_setting('app.tenant', true), '')::bigint
    AND current_setting('app.role', true) = 'TRAVELER'
    AND guest_no = NULLIF(current_setting('app.subject', true), '')::bigint
);
COMMIT;
