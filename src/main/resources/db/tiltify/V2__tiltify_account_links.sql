CREATE TABLE tiltify_account_links (
    hytale_uuid uuid PRIMARY KEY,
    hytale_username text NOT NULL,
    tiltify_user_id text NOT NULL UNIQUE,
    tiltify_username text,
    email_hash text,
    has_donated boolean NOT NULL DEFAULT false,
    linked_at timestamptz NOT NULL DEFAULT now(),
    updated_at timestamptz NOT NULL DEFAULT now()
);

CREATE INDEX idx_tiltify_account_links_email_hash ON tiltify_account_links (email_hash);
