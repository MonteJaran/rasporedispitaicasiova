-- Migracija za postojece baze: status/otkazivanja/nadoknade i uloge predavaca.
-- seed.sql ove kolone vec sadrzi, pa je ova skripta namijenjena bazama
-- koje su napravljene prije tih izmjena. Moze se pokrenuti vise puta.
--
-- Pokretanje:
--   psql -h 127.0.0.1 -p 5433 -U <korisnik> -d <baza> -f db/migrations/2026-12-18_status_i_role.sql

BEGIN;

-- 1) academic_event: status, razlog i vrijeme otkazivanja, veza na nadoknadu
ALTER TABLE public.academic_event
    ADD COLUMN IF NOT EXISTS status_enum character varying(20) DEFAULT 'SCHEDULED' NOT NULL,
    ADD COLUMN IF NOT EXISTS cancellation_reason text,
    ADD COLUMN IF NOT EXISTS cancelled_at timestamp without time zone,
    ADD COLUMN IF NOT EXISTS makeup_for_event_id bigint;

ALTER TABLE public.academic_event
    DROP CONSTRAINT IF EXISTS academic_event_status_chk;

ALTER TABLE public.academic_event
    ADD CONSTRAINT academic_event_status_chk
    CHECK ((status_enum)::text = ANY ((ARRAY['SCHEDULED'::character varying, 'HELD'::character varying, 'CANCELLED'::character varying, 'MAKEUP'::character varying])::text[]));

CREATE INDEX IF NOT EXISTS idx_academic_event_makeup_for
    ON public.academic_event (makeup_for_event_id);

ALTER TABLE public.academic_event
    DROP CONSTRAINT IF EXISTS academic_event_makeup_for_event_id_fkey;

ALTER TABLE public.academic_event
    ADD CONSTRAINT academic_event_makeup_for_event_id_fkey
    FOREIGN KEY (makeup_for_event_id)
    REFERENCES public.academic_event(id) ON DELETE SET NULL;

-- 2) course_professor.role
-- Podrazumijevana vrijednost je 'BOTH'. Da postojeca podjela na predavace i
-- asistente ne bi bila izgubljena, kolona se pri prvom dodavanju popunjava iz
-- is_assistant. Ako kolona vec postoji, podaci se ne diraju.
DO $$
DECLARE kolona_postoji boolean;
BEGIN
    SELECT EXISTS (
        SELECT 1 FROM information_schema.columns
        WHERE table_schema = 'public'
          AND table_name = 'course_professor'
          AND column_name = 'role'
    ) INTO kolona_postoji;

    IF NOT kolona_postoji THEN
        ALTER TABLE public.course_professor
            ADD COLUMN role character varying(20) DEFAULT 'BOTH'::character varying NOT NULL;

        UPDATE public.course_professor
           SET role = CASE WHEN is_assistant THEN 'EXERCISE' ELSE 'LECTURE' END;
    END IF;
END
$$;

-- 3) user_account: veza na profesora
ALTER TABLE public.user_account
    ADD COLUMN IF NOT EXISTS professor_id bigint;

COMMIT;
