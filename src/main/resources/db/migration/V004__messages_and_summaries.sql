-- Owner 3. History is append-only at the service boundary.
CREATE TABLE messages (
 id uuid PRIMARY KEY,
 owner_id uuid NOT NULL,
 conversation_id uuid NOT NULL,
 task_id uuid NOT NULL,
 sequence bigint NOT NULL CHECK (sequence > 0),
 message_index integer NOT NULL CHECK (message_index >= 0),
 role text NOT NULL CHECK (role IN ('USER','ASSISTANT','TOOL')),
 message jsonb NOT NULL CHECK (jsonb_typeof(message)='object'),
 created_at timestamptz NOT NULL DEFAULT now(),
 UNIQUE (conversation_id,sequence),
 UNIQUE (task_id,message_index),
 FOREIGN KEY (owner_id,conversation_id,task_id) REFERENCES tasks(owner_id,conversation_id,id),
 CHECK ((message_index=0 AND role='USER') OR (message_index>0 AND role IN ('ASSISTANT','TOOL'))),
 CHECK (message ? 'role' AND message->>'role'=role)
);
CREATE TABLE context_summaries (
 conversation_id uuid PRIMARY KEY,
 owner_id uuid NOT NULL,
 through_sequence bigint NOT NULL CHECK (through_sequence > 0),
 text text NOT NULL,
 created_at timestamptz NOT NULL DEFAULT now(),
 FOREIGN KEY (owner_id,conversation_id) REFERENCES conversations(owner_id,id),
 FOREIGN KEY (conversation_id,through_sequence) REFERENCES messages(conversation_id,sequence)
);
