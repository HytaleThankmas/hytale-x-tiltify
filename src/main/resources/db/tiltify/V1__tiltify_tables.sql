CREATE TABLE tiltify_donors (
    email text PRIMARY KEY,
    name text NOT NULL,
    hytale_uuid uuid,
    hytale_username text,
    total_donated double precision NOT NULL DEFAULT 0.0
);

CREATE TABLE tiltify_donations (
    id text PRIMARY KEY,
    donor_email text NOT NULL REFERENCES tiltify_donors(email),
    amount double precision NOT NULL,
    currency text NOT NULL,
    comment text,
    reward_json text,
    created_at timestamptz NOT NULL DEFAULT now()
);
