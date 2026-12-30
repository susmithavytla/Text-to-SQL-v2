-- Optional test data for the small second domain. Run only in a fresh demo database.
-- This fixture grants no user access and does not install runtime policies.
BEGIN;
CREATE SCHEMA travel;
REVOKE ALL ON SCHEMA travel FROM PUBLIC;
CREATE TABLE travel.travelers (
    org_key bigint NOT NULL,
    traveler_no bigint NOT NULL,
    display_name text NOT NULL,
    PRIMARY KEY (org_key, traveler_no)
);
CREATE TABLE travel.bookings (
    org_key bigint NOT NULL,
    booking_no bigint NOT NULL,
    guest_no bigint NOT NULL,
    booked_on date NOT NULL,
    status text NOT NULL CHECK (status IN ('CONFIRMED','CANCELLED')),
    PRIMARY KEY (org_key, booking_no),
    FOREIGN KEY (org_key, guest_no) REFERENCES travel.travelers (org_key, traveler_no)
);
INSERT INTO travel.travelers VALUES (7,11,'Sam'),(7,12,'Lee'),(8,11,'Sam');
-- Organization 7, traveler 11 has two confirmed January bookings.
INSERT INTO travel.bookings VALUES
 (7,101,11,'2026-01-01','CONFIRMED'), (7,102,11,'2026-01-31','CONFIRMED'),
 (7,103,11,'2026-01-12','CANCELLED'), (7,104,11,'2026-02-01','CONFIRMED'),
 (7,105,12,'2026-01-08','CONFIRMED'), (8,101,11,'2026-01-08','CONFIRMED');
COMMIT;
