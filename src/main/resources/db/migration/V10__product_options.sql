-- Phase C.1: products have 0-3 named options ("Colour", "Length", "Storage"...) instead of fixed colour and size.
-- product.option_names lists them in order; variant.option_values holds that variant's value for each, in the same
-- order (every variant has a value for every option of its product).
ALTER TABLE product ADD COLUMN option_names TEXT[] NOT NULL DEFAULT '{}';
ALTER TABLE variant ADD COLUMN option_values TEXT[] NOT NULL DEFAULT '{}';

UPDATE product p SET option_names = array_remove(ARRAY[
    CASE WHEN EXISTS (SELECT 1 FROM variant v WHERE v.product_id = p.id AND v.colour IS NOT NULL) THEN 'Colour' END,
    CASE WHEN EXISTS (SELECT 1 FROM variant v WHERE v.product_id = p.id AND v.size IS NOT NULL) THEN 'Size' END
], NULL);

-- '-' only for a variant that lacked a value its siblings have (never made by the console's colour x size grid).
UPDATE variant v SET option_values = array_remove(ARRAY[
    CASE WHEN 'Colour' = ANY (p.option_names) THEN coalesce(v.colour, '-') END,
    CASE WHEN 'Size' = ANY (p.option_names) THEN coalesce(v.size, '-') END
], NULL)
FROM product p WHERE p.id = v.product_id;

ALTER TABLE variant DROP COLUMN colour, DROP COLUMN size;   -- also drops their UNIQUE (product_id, colour, size)
ALTER TABLE variant ADD CONSTRAINT variant_product_options UNIQUE (product_id, option_values);

-- Drafts in progress: an item's "variant" (one colour) becomes "options" (a list of chosen values).
UPDATE conversation_state SET draft = jsonb_set(draft, '{items}', (
    SELECT coalesce(jsonb_agg(
        (i - 'variant') || jsonb_build_object('options',
            CASE WHEN jsonb_typeof(i -> 'variant') = 'string' THEN jsonb_build_array(i -> 'variant') ELSE '[]'::jsonb END)
    ), '[]'::jsonb)
    FROM jsonb_array_elements(draft -> 'items') i
))
WHERE draft IS NOT NULL AND jsonb_typeof(draft -> 'items') = 'array';
