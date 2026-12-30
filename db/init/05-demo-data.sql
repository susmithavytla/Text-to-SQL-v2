-- Synthetic demo data only. Load on a fresh copy of the demo schemas.
-- Bank 2 deliberately reuses IDs from bank 1. Names are not unique.
BEGIN;
SET LOCAL search_path = banking, pg_catalog;
INSERT INTO banks VALUES (1, 'River Bank'), (2, 'Valley Bank');
INSERT INTO branches VALUES (1, 10, 'Central'), (1, 20, 'North'), (2, 10, 'Central');
INSERT INTO customers VALUES
    (1, 101, 'Asha'), (1, 102, 'Dev'), (1, 103, 'Asha'), (2, 101, 'Asha');

INSERT INTO accounts VALUES
    (1, 1001, 10, 'SAVINGS', 'OPEN', '2025-06-10', 45000, '2026-02-28', NULL, NULL, NULL),
    (1, 1002, 10, 'FIXED_DEPOSIT', 'OPEN', '2026-01-08', 50000, '2026-02-28', '2027-01-08', 6.50, NULL),
    (1, 1003, 10, 'RECURRING_DEPOSIT', 'OPEN', '2026-01-15', 4000, '2026-02-28', '2027-01-15', 6.00, 2000),
    (1, 1004, 10, 'SAVINGS', 'CLOSED', '2024-01-01', 0, '2025-12-01', NULL, NULL, NULL),
    (1, 2001, 20, 'CURRENT', 'OPEN', '2025-12-20', 78000, '2026-02-28', NULL, NULL, NULL),
    (2, 1001, 10, 'SAVINGS', 'OPEN', '2025-01-01', 990000, '2026-02-28', NULL, NULL, NULL);
INSERT INTO account_holders VALUES
    (1, 1001, 101, 'PRIMARY'), (1, 1001, 102, 'JOINT'), (1, 1002, 102, 'SOLE'),
    (1, 1003, 101, 'SOLE'), (1, 1004, 101, 'SOLE'), (1, 2001, 103, 'SOLE'), (2, 1001, 101, 'SOLE');

-- Branch 10 in January has 3 posted transactions totaling 20,000.
-- Two belong to the joint account and count once each in branch totals.
INSERT INTO deposits VALUES
    (1, 301, 1001, '2026-01-01', 10000, 'POSTED'),
    (1, 302, 1001, '2026-01-31', 5000, 'POSTED'),
    (1, 303, 1001, '2026-01-12', 9000, 'REVERSED'),
    (1, 304, 1002, '2026-01-08', 5000, 'POSTED'),
    (1, 305, 2001, '2026-01-18', 8000, 'POSTED'),
    (1, 306, 1001, '2026-02-01', 750, 'POSTED'),
    (2, 301, 1001, '2026-01-01', 900000, 'POSTED');

INSERT INTO cards VALUES
    (1, 401, 101, 10, '0142', 1001), (1, 402, 102, 10, '1182', NULL), (2, 401, 101, 10, '7102', NULL);
INSERT INTO card_payments VALUES
    (1, 501, 401, '2026-01-10', 1000, 'POSTED'),
    (1, 502, 401, '2026-01-30', 1500, 'POSTED'),
    (1, 503, 401, '2026-01-31', 700, 'REVERSED'),
    (1, 504, 402, '2026-01-18', 3500, 'POSTED'),
    (2, 501, 401, '2026-01-10', 65000, 'POSTED');

-- Four January disbursements in branch 10, three when card loans are excluded.
-- Another branch issued one loan to the same customer. Null means still pending.
INSERT INTO loans VALUES
    (1, 5001, 10, 101, 'HOME', NULL, '2026-01-01', 500000),
    (1, 5002, 10, 101, 'CARD', 401, '2026-01-12', 20000),
    (1, 5003, 10, 102, 'HOME', NULL, '2026-01-20', 300000),
    (1, 5004, 10, 102, 'PERSONAL', NULL, '2026-01-31', 100000),
    (1, 5005, 20, 101, 'AUTO', NULL, '2026-01-24', 150000),
    (1, 5006, 10, 101, 'PERSONAL', NULL, NULL, 55000),
    (1, 5007, 10, 103, 'AUTO', NULL, '2026-02-01', 240000),
    (1, 5008, 10, 103, 'HOME', NULL, '2025-12-31', 400000),
    (2, 5001, 10, 101, 'HOME', NULL, '2026-01-01', 9000000);

-- On Jan 31, customer 101 has one overdue installment of 6,000.
-- Due today, future, reversed, and later allocations test date boundaries.
INSERT INTO installments VALUES
    (1, 5001, 1, '2026-01-15', 10000), (1, 5001, 2, '2026-02-15', 10000),
    (1, 5002, 1, '2026-01-31', 2000), (1, 5003, 1, '2026-01-28', 9000),
    (2, 5001, 1, '2026-01-15', 80000);
INSERT INTO emi_payments VALUES
    (1, 601, 5001, 1, '2026-01-14', 2500, 'POSTED'),
    (1, 602, 5001, 1, '2026-01-31', 1500, 'POSTED'),
    (1, 603, 5001, 1, '2026-01-23', 7000, 'REVERSED'),
    (1, 604, 5001, 1, '2026-02-02', 6000, 'POSTED'),
    (1, 605, 5003, 1, '2026-01-28', 9000, 'POSTED'),
    (2, 601, 5001, 1, '2026-01-14', 35000, 'POSTED');

-- Branch 20 tests the difference between a zero target and a missing target.
INSERT INTO monthly_targets VALUES
    (1, 10, '2026-01-01', 'LOAN_COUNT', 4), (1, 10, '2026-01-01', 'DEPOSIT_AMOUNT', 25000),
    (1, 20, '2026-01-01', 'LOAN_COUNT', 0), (2, 10, '2026-01-01', 'LOAN_COUNT', 8);
COMMIT;
