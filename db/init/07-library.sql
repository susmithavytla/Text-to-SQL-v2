-- A separately provisioned catalog. Only the administrator's JSON upload activates it.
BEGIN;
CREATE SCHEMA library;
REVOKE ALL ON SCHEMA library FROM PUBLIC;

CREATE TABLE library.books (
    network_id bigint NOT NULL,
    site_id bigint NOT NULL,
    book_no bigint NOT NULL,
    genre text NOT NULL CHECK (genre IN ('HISTORY', 'SCIENCE', 'FICTION')),
    PRIMARY KEY (network_id, site_id, book_no)
);

CREATE TABLE library.checkouts (
    network_id bigint NOT NULL,
    site_id bigint NOT NULL,
    checkout_no bigint NOT NULL,
    book_no bigint NOT NULL,
    checked_out_on date NOT NULL,
    returned_on date,
    status text NOT NULL CHECK (status IN ('OPEN', 'RETURNED', 'VOID')),
    channel text NOT NULL CHECK (channel IN ('DESK', 'KIOSK')),
    PRIMARY KEY (network_id, site_id, checkout_no),
    FOREIGN KEY (network_id, site_id, book_no) REFERENCES library.books (network_id, site_id, book_no),
    CHECK (returned_on IS NULL OR returned_on >= checked_out_on),
    CHECK ((status = 'RETURNED') = (returned_on IS NOT NULL))
);

-- Repeat local identifiers across sites and networks to expose any isolation errors.
INSERT INTO library.books VALUES
    (9,31,1,'HISTORY'), (9,31,2,'HISTORY'), (9,31,3,'SCIENCE'), (9,31,4,'FICTION'),
    (9,31,5,'SCIENCE'), (9,31,6,'FICTION'), (9,32,1,'HISTORY'), (10,31,1,'FICTION');
INSERT INTO library.checkouts VALUES
    (9,31,1,1,'2026-01-01',NULL,'OPEN','DESK'),
    (9,31,2,2,'2026-01-18',NULL,'OPEN','KIOSK'),
    (9,31,3,3,'2026-01-31',NULL,'OPEN','DESK'),
    (9,31,4,4,'2026-01-03','2026-01-12','RETURNED','KIOSK'),
    (9,31,5,4,'2026-01-24',NULL,'VOID','KIOSK'),
    (9,31,6,5,'2026-02-01',NULL,'OPEN','DESK'),
    (9,31,7,6,'2025-12-28','2026-01-01','RETURNED','DESK'),
    (9,32,1,1,'2026-01-01',NULL,'OPEN','KIOSK'),
    (10,31,1,1,'2026-01-01',NULL,'OPEN','DESK');

GRANT USAGE ON SCHEMA library TO question_reader;
GRANT SELECT ON library.books, library.checkouts TO question_reader;
ALTER TABLE library.books ENABLE ROW LEVEL SECURITY;
ALTER TABLE library.checkouts ENABLE ROW LEVEL SECURITY;

CREATE POLICY librarian_books ON library.books FOR SELECT TO question_reader USING (
    current_setting('app.role', true) = 'LIBRARIAN'
    AND network_id = NULLIF(current_setting('app.tenant', true), '')::bigint
    AND site_id = NULLIF(current_setting('app.unit', true), '')::bigint
);
CREATE POLICY librarian_checkouts ON library.checkouts FOR SELECT TO question_reader USING (
    current_setting('app.role', true) = 'LIBRARIAN'
    AND network_id = NULLIF(current_setting('app.tenant', true), '')::bigint
    AND site_id = NULLIF(current_setting('app.unit', true), '')::bigint
);
COMMIT;
