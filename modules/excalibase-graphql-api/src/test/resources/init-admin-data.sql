CREATE TABLE public.orders (id SERIAL PRIMARY KEY, owner TEXT NOT NULL, amount INT NOT NULL, secret_note TEXT);
INSERT INTO public.orders (owner, amount, secret_note) VALUES ('ann', 10, 'note-for-ann'), ('bob', 20, 'note-for-bob');
