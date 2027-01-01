-- SEC.8: a row can only point at rows of its own shop. The old single-column foreign keys stay (they carry the
-- ON DELETE rules); these add business_id to each reference, so an order item can't use another shop's variant even
-- if a bug or a crafted id tried. Nullable references are skipped while null (MATCH SIMPLE).
-- Any existing row that points across shops makes this migration fail, which is what we want to know.

ALTER TABLE product        ADD CONSTRAINT product_id_business        UNIQUE (id, business_id);
ALTER TABLE variant        ADD CONSTRAINT variant_id_business        UNIQUE (id, business_id);
ALTER TABLE customer       ADD CONSTRAINT customer_id_business       UNIQUE (id, business_id);
ALTER TABLE customer_order ADD CONSTRAINT customer_order_id_business UNIQUE (id, business_id);
ALTER TABLE message_log    ADD CONSTRAINT message_log_id_business    UNIQUE (id, business_id);

ALTER TABLE variant
    ADD CONSTRAINT variant_product_same_shop FOREIGN KEY (product_id, business_id) REFERENCES product (id, business_id);
ALTER TABLE customer_order
    ADD CONSTRAINT customer_order_customer_same_shop FOREIGN KEY (customer_id, business_id) REFERENCES customer (id, business_id),
    ADD CONSTRAINT customer_order_source_same_shop FOREIGN KEY (source_message_id, business_id) REFERENCES message_log (id, business_id);
ALTER TABLE order_item
    ADD CONSTRAINT order_item_order_same_shop FOREIGN KEY (order_id, business_id) REFERENCES customer_order (id, business_id),
    ADD CONSTRAINT order_item_variant_same_shop FOREIGN KEY (variant_id, business_id) REFERENCES variant (id, business_id);
ALTER TABLE payment
    ADD CONSTRAINT payment_order_same_shop FOREIGN KEY (order_id, business_id) REFERENCES customer_order (id, business_id);
ALTER TABLE message_log
    ADD CONSTRAINT message_log_customer_same_shop FOREIGN KEY (customer_id, business_id) REFERENCES customer (id, business_id);
ALTER TABLE audio_asset
    ADD CONSTRAINT audio_asset_message_same_shop FOREIGN KEY (message_log_id, business_id) REFERENCES message_log (id, business_id);
ALTER TABLE conversation_state
    ADD CONSTRAINT conversation_state_customer_same_shop FOREIGN KEY (customer_id, business_id) REFERENCES customer (id, business_id);
ALTER TABLE handoff
    ADD CONSTRAINT handoff_customer_same_shop FOREIGN KEY (customer_id, business_id) REFERENCES customer (id, business_id),
    ADD CONSTRAINT handoff_message_same_shop FOREIGN KEY (message_log_id, business_id) REFERENCES message_log (id, business_id);
ALTER TABLE conversation_turn
    ADD CONSTRAINT conversation_turn_customer_same_shop FOREIGN KEY (customer_id, business_id) REFERENCES customer (id, business_id),
    ADD CONSTRAINT conversation_turn_message_same_shop FOREIGN KEY (message_log_id, business_id) REFERENCES message_log (id, business_id),
    ADD CONSTRAINT conversation_turn_order_same_shop FOREIGN KEY (order_id, business_id) REFERENCES customer_order (id, business_id);
ALTER TABLE order_event
    ADD CONSTRAINT order_event_order_same_shop FOREIGN KEY (order_id, business_id) REFERENCES customer_order (id, business_id);
ALTER TABLE customer_note
    ADD CONSTRAINT customer_note_customer_same_shop FOREIGN KEY (customer_id, business_id) REFERENCES customer (id, business_id);
ALTER TABLE product_photo
    ADD CONSTRAINT product_photo_product_same_shop FOREIGN KEY (product_id, business_id) REFERENCES product (id, business_id) ON DELETE CASCADE;
ALTER TABLE photo_match
    ADD CONSTRAINT photo_match_message_same_shop FOREIGN KEY (message_log_id, business_id) REFERENCES message_log (id, business_id) ON DELETE CASCADE;
