-- =====================================================================
-- Synergic POS - MySQL 8.0.16+ schema
-- Written from DatabaseHelper.kt, DB version 23 (final schema a running tablet
-- ends up with: onCreate + every onUpgrade migration + the onOpen additions).
--
-- Conversion notes:
--   INTEGER PK AUTOINCREMENT -> BIGINT AUTO_INCREMENT
--   REAL -> DOUBLE, BLOB -> LONGBLOB, 0/1 flags -> TINYINT
--   datetime('now','localtime') -> CURRENT_TIMESTAMP (created_at only)
--   The app stores dates/times as TEXT strings; they stay VARCHAR so synced
--   rows go in as-is. modified_at is VARCHAR(30) for the same reason.
--   TEXT columns cannot carry a DEFAULT in MySQL, so defaulted text is VARCHAR.
--   CHECK constraints need MySQL 8.0.16+ (older versions parse but ignore them).
--   `default` is a reserved word and is back-quoted.
--
-- Not ported: the SQLite AFTER INSERT triggers that set sku = id on
-- md_products / md_product_rates (MySQL cannot update the row it just inserted,
-- and the id is not known in a BEFORE trigger). Do it after insert, e.g.
--   UPDATE md_products SET sku = id WHERE sku IS NULL OR TRIM(sku) = '';
-- The store_id triggers are ported as BEFORE INSERT triggers at the bottom.
-- =====================================================================

CREATE DATABASE IF NOT EXISTS synergic_pos CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci;
USE synergic_pos;

SET FOREIGN_KEY_CHECKS = 0;

-- =====================================================================
-- MASTER TABLES (md_)
-- =====================================================================

CREATE TABLE IF NOT EXISTS md_registration (
    store_id BIGINT AUTO_INCREMENT PRIMARY KEY,
    outlet_id BIGINT,
    store_name VARCHAR(255),
    address TEXT,
    phone_no VARCHAR(30),
    store_gstin VARCHAR(30),
    device_id VARCHAR(100),
    registration_dt VARCHAR(30),
    registration_upto VARCHAR(30),
    verify_flag TINYINT NOT NULL DEFAULT 0,
    verified_by VARCHAR(100),
    verified_at VARCHAR(30)
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS md_users (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    store_id BIGINT,
    outlet_id BIGINT,
    user_id VARCHAR(100) UNIQUE,
    password VARCHAR(255),
    user_name VARCHAR(150),
    phone_no VARCHAR(30),
    role CHAR(1),
    is_blocked TINYINT NOT NULL DEFAULT 0,
    shift_id BIGINT,
    access_master TINYINT DEFAULT 0,
    access_settings TINYINT DEFAULT 0,
    access_reports TINYINT DEFAULT 0,
    access_about_app TINYINT DEFAULT 0,
    created_at DATETIME DEFAULT CURRENT_TIMESTAMP,
    modified_at VARCHAR(30),
    created_by VARCHAR(100),
    modified_by VARCHAR(100),
    CONSTRAINT chk_md_users_role CHECK (role IN ('S','A','G')),
    CONSTRAINT fk_md_users_store FOREIGN KEY (store_id) REFERENCES md_registration(store_id)
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS md_shifts (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    store_id BIGINT,
    shift_name VARCHAR(100),
    from_time VARCHAR(5),               -- 'HH:mm'
    to_time VARCHAR(5),                 -- 'HH:mm'; earlier than from_time = crosses midnight
    created_at DATETIME DEFAULT CURRENT_TIMESTAMP,
    modified_at VARCHAR(30),
    created_by VARCHAR(100),
    modified_by VARCHAR(100)
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS md_category (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    store_id BIGINT,
    category_name VARCHAR(150),
    category_image LONGBLOB,
    created_at DATETIME DEFAULT CURRENT_TIMESTAMP,
    modified_at VARCHAR(30),
    created_by VARCHAR(100),
    modified_by VARCHAR(100)
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS md_units (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    store_id BIGINT,
    unit_name VARCHAR(100),
    unit_symbol VARCHAR(30),
    fraction_flag TINYINT NOT NULL DEFAULT 0,
    created_at DATETIME DEFAULT CURRENT_TIMESTAMP,
    modified_at VARCHAR(30),
    created_by VARCHAR(100),
    modified_by VARCHAR(100)
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS md_rate_name (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    store_id BIGINT,
    rate_name VARCHAR(100) NOT NULL,
    is_active TINYINT NOT NULL DEFAULT 1,
    created_at DATETIME DEFAULT CURRENT_TIMESTAMP,
    modified_at VARCHAR(30),
    created_by VARCHAR(100),
    modified_by VARCHAR(100)
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS md_charges (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    store_id BIGINT,
    charge_name VARCHAR(150) NOT NULL,
    percentage DOUBLE NOT NULL DEFAULT 0,
    charge_type VARCHAR(20) DEFAULT 'PERCENTAGE',   -- percentage or rupees
    applicability VARCHAR(100) DEFAULT 'BOTH',      -- comma list of order modes
    charge_kind VARCHAR(20) DEFAULT 'EXTRA',        -- EXTRA | PARCEL
    is_enabled TINYINT NOT NULL DEFAULT 1,
    is_active TINYINT NOT NULL DEFAULT 1,
    created_at DATETIME DEFAULT CURRENT_TIMESTAMP,
    modified_at VARCHAR(30),
    created_by VARCHAR(100),
    modified_by VARCHAR(100)
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS md_products (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    store_id BIGINT,
    product_name VARCHAR(255),
    sku VARCHAR(100),
    brand VARCHAR(150),
    hsn_code VARCHAR(30),
    stock_alert_qty DOUBLE DEFAULT 0,
    bar_code VARCHAR(100),
    category_id BIGINT,
    product_image LONGBLOB,
    food_type VARCHAR(30),
    spice_level VARCHAR(30),
    prep_time VARCHAR(30),
    availability VARCHAR(30),
    regional_name VARCHAR(255),         -- legacy; superseded by md_product_names
    created_at DATETIME DEFAULT CURRENT_TIMESTAMP,
    modified_at VARCHAR(30),
    created_by VARCHAR(100),
    modified_by VARCHAR(100),
    KEY idx_md_products_category (category_id),
    KEY idx_md_products_store (store_id),
    CONSTRAINT fk_md_products_store FOREIGN KEY (store_id) REFERENCES md_registration(store_id),
    CONSTRAINT fk_md_products_category FOREIGN KEY (category_id) REFERENCES md_category(id)
) ENGINE=InnoDB;

-- A product's name in one language; one row per product per language.
CREATE TABLE IF NOT EXISTS md_product_names (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    store_id BIGINT,
    product_id BIGINT NOT NULL,
    lang_code VARCHAR(20) NOT NULL,
    regional_name VARCHAR(255),
    created_at DATETIME DEFAULT CURRENT_TIMESTAMP,
    modified_at VARCHAR(30),
    created_by VARCHAR(100),
    modified_by VARCHAR(100),
    UNIQUE KEY uq_md_product_names_prod_lang (product_id, lang_code),
    CONSTRAINT fk_md_product_names_product FOREIGN KEY (product_id) REFERENCES md_products(id)
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS md_product_rates (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    store_id BIGINT,
    outlet_id BIGINT,
    product_id BIGINT,
    sku VARCHAR(100),
    batch_no VARCHAR(100),
    rate_name VARCHAR(100),
    rate_name_id BIGINT,
    rate DOUBLE,
    unit_id BIGINT,
    cgst_rate DOUBLE,
    sgst_rate DOUBLE,
    igst_rate DOUBLE,
    vat_rate DOUBLE,
    discount DOUBLE DEFAULT 0,
    discount_type CHAR(1),
    sale_price DOUBLE,
    sell_price DOUBLE,                  -- duplicate of sale_price; app reads COALESCE(sell_price, sale_price)
    purchase_price DOUBLE,
    `default` TINYINT DEFAULT 0,
    created_at DATETIME DEFAULT CURRENT_TIMESTAMP,
    modified_at VARCHAR(30),
    created_by VARCHAR(100),
    modified_by VARCHAR(100),
    KEY idx_md_product_rates_product (product_id),
    CONSTRAINT chk_md_product_rates_disc CHECK (discount_type IN ('P','A'))
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS md_customers (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    store_id BIGINT,
    outlet_id BIGINT,
    customer_name VARCHAR(255),
    customer_address TEXT,
    phone_number VARCHAR(30),
    customer_type CHAR(1) DEFAULT 'N',
    dob VARCHAR(30),
    dom VARCHAR(30),
    gstin VARCHAR(30),
    credit_enabled TINYINT NOT NULL DEFAULT 0,
    credit_limit DOUBLE DEFAULT 0,
    credit_days INT DEFAULT 0,
    balance_amount DOUBLE DEFAULT 0,
    created_at DATETIME DEFAULT CURRENT_TIMESTAMP,
    modified_at VARCHAR(30),
    created_by VARCHAR(100),
    modified_by VARCHAR(100),
    CONSTRAINT chk_md_customers_type CHECK (customer_type IN ('N','R','H'))
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS md_description (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    store_id BIGINT,
    outlet_id BIGINT,
    description_name VARCHAR(255),
    description_type VARCHAR(10),
    description_id_auto VARCHAR(50),
    created_at DATETIME DEFAULT CURRENT_TIMESTAMP,
    modified_at VARCHAR(30),
    created_by VARCHAR(100),
    modified_by VARCHAR(100),
    CONSTRAINT chk_md_description_type CHECK (description_type IN ('RECEIPT','PAYMENT'))
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS md_waiters (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    store_id BIGINT,
    outlet_id BIGINT,
    waiter_name VARCHAR(150),
    table_no_from VARCHAR(20),
    table_no_to VARCHAR(20),
    created_at DATETIME DEFAULT CURRENT_TIMESTAMP,
    modified_at VARCHAR(30),
    created_by VARCHAR(100),
    modified_by VARCHAR(100)
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS md_headers (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    store_id BIGINT,
    header_number INT,
    header_text TEXT,
    font_size VARCHAR(20),
    is_bold TINYINT NOT NULL DEFAULT 0,
    is_enabled TINYINT NOT NULL DEFAULT 1,
    header_type VARCHAR(10),
    created_at DATETIME DEFAULT CURRENT_TIMESTAMP,
    modified_at VARCHAR(30),
    created_by VARCHAR(100),
    modified_by VARCHAR(100),
    CONSTRAINT chk_md_headers_no CHECK (header_number BETWEEN 1 AND 10),
    CONSTRAINT chk_md_headers_font CHECK (font_size IN ('SMALL','MEDIUM','BIG','EXTRA_LARGE')),
    CONSTRAINT chk_md_headers_type CHECK (header_type IN ('BILL','KOT'))
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS md_footers (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    store_id BIGINT,
    footer_number INT,
    footer_text TEXT,
    font_size VARCHAR(20),
    is_bold TINYINT NOT NULL DEFAULT 0,
    is_enabled TINYINT NOT NULL DEFAULT 1,
    footer_type VARCHAR(10),
    created_at DATETIME DEFAULT CURRENT_TIMESTAMP,
    modified_at VARCHAR(30),
    created_by VARCHAR(100),
    modified_by VARCHAR(100),
    CONSTRAINT chk_md_footers_no CHECK (footer_number BETWEEN 1 AND 10),
    CONSTRAINT chk_md_footers_font CHECK (font_size IN ('SMALL','MEDIUM','BIG','EXTRA_LARGE')),
    CONSTRAINT chk_md_footers_type CHECK (footer_type IN ('BILL','KOT'))
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS md_captions (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    store_id BIGINT,
    caption_number INT,
    caption_text TEXT,
    font_size VARCHAR(20),
    is_bold TINYINT NOT NULL DEFAULT 0,
    is_enabled TINYINT NOT NULL DEFAULT 1,
    caption_type VARCHAR(10),
    created_at DATETIME DEFAULT CURRENT_TIMESTAMP,
    modified_at VARCHAR(30),
    created_by VARCHAR(100),
    modified_by VARCHAR(100),
    CONSTRAINT chk_md_captions_no CHECK (caption_number BETWEEN 1 AND 10),
    CONSTRAINT chk_md_captions_font CHECK (font_size IN ('SMALL','MEDIUM','BIG','EXTRA_LARGE')),
    CONSTRAINT chk_md_captions_type CHECK (caption_type IN ('BILL','DUPLICATE','CREDIT','CANCELLED'))
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS md_logos (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    store_id BIGINT,
    logo_type VARCHAR(20),
    logo_image LONGBLOB,
    created_at DATETIME DEFAULT CURRENT_TIMESTAMP,
    modified_at VARCHAR(30),
    created_by VARCHAR(100),
    modified_by VARCHAR(100),
    CONSTRAINT chk_md_logos_type CHECK (logo_type IN ('BILL_HEADER','BILL_FOOTER','KOT_HEADER','KOT_FOOTER'))
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS md_qr (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    store_id BIGINT,
    outlet_id BIGINT,
    qr_code TEXT,
    created_at DATETIME DEFAULT CURRENT_TIMESTAMP,
    modified_at VARCHAR(30),
    created_by VARCHAR(100),
    modified_by VARCHAR(100)
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS md_app_settings (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    store_id BIGINT,
    outlet_id BIGINT,
    device_id VARCHAR(100),
    setting_name VARCHAR(150),
    setting_value TEXT,
    setting_type CHAR(1),
    created_at DATETIME DEFAULT CURRENT_TIMESTAMP,
    modified_at VARCHAR(30),
    created_by VARCHAR(100),
    modified_by VARCHAR(100),
    CONSTRAINT chk_md_app_settings_type CHECK (setting_type IN ('G','B','T','I','A'))
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS md_supplier (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    store_id BIGINT,
    sup_name VARCHAR(255),
    contact_person VARCHAR(150),
    sup_phone VARCHAR(30),
    sup_addr TEXT,
    sup_gstin VARCHAR(30),
    created_at DATETIME DEFAULT CURRENT_TIMESTAMP,
    modified_at VARCHAR(30),
    created_by VARCHAR(100),
    modified_by VARCHAR(100)
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS md_batch_stock (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    store_id BIGINT,
    outlet_id BIGINT,
    product_id BIGINT,
    batch_no VARCHAR(100),
    mfg_date VARCHAR(30),
    expiry_date VARCHAR(30),
    current_quantity DOUBLE DEFAULT 0,
    last_stock_update VARCHAR(30),
    created_at DATETIME DEFAULT CURRENT_TIMESTAMP,
    modified_at VARCHAR(30),
    created_by VARCHAR(100),
    modified_by VARCHAR(100),
    KEY idx_md_batch_stock_product (product_id),
    CONSTRAINT fk_md_batch_stock_product FOREIGN KEY (product_id) REFERENCES md_products(id)
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS md_version (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    version VARCHAR(50),
    last_updated_on VARCHAR(30)
) ENGINE=InnoDB;

-- Printer connection per purpose (BILL / KOT / BARCODE); is_selected marks the live one.
CREATE TABLE IF NOT EXISTS md_printer (
    sl_no BIGINT PRIMARY KEY,
    printer_purpose VARCHAR(20),
    printer_type VARCHAR(20),
    printer_ip VARCHAR(100),
    paper_mm INT,
    is_selected TINYINT DEFAULT 0
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS md_operating_printer (
    sl_no BIGINT PRIMARY KEY,
    printer_name VARCHAR(150),
    printer VARCHAR(150),
    value VARCHAR(255),
    print_flag TINYINT DEFAULT 0,
    default_flag TINYINT DEFAULT 0,
    paper_mm INT DEFAULT 80
) ENGINE=InnoDB;

-- ---- Restaurant: sections, tables, sub-tables, waiters -------------------

CREATE TABLE IF NOT EXISTS md_section (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    store_id BIGINT,
    outlet_id BIGINT,
    section_name VARCHAR(150) NOT NULL,
    no_of_tables INT DEFAULT 0,
    price_list_id BIGINT,               -- a rate tier (md_rate_name / md_product_rates.rate_name)
    service_charge DOUBLE DEFAULT 0,
    is_active TINYINT NOT NULL DEFAULT 1,
    created_at DATETIME DEFAULT CURRENT_TIMESTAMP,
    modified_at VARCHAR(30),
    created_by VARCHAR(100),
    modified_by VARCHAR(100)
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS md_table (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    store_id BIGINT,
    outlet_id BIGINT,
    section_id BIGINT,
    no_of_tables INT DEFAULT 0,
    from_table_no INT,
    to_table_no INT,
    table_code VARCHAR(50),
    floor_no VARCHAR(30),
    seating_capacity INT DEFAULT 0,
    table_status VARCHAR(20) DEFAULT 'Available',
    waiter_id BIGINT,
    remarks TEXT,
    created_at DATETIME DEFAULT CURRENT_TIMESTAMP,
    modified_at VARCHAR(30),
    created_by VARCHAR(100),
    modified_by VARCHAR(100),
    CONSTRAINT chk_md_table_status CHECK (table_status IN
        ('Available','Occupied','Reserved','Cleaning','Billing','Blocked','KOT Printed')),
    CONSTRAINT fk_md_table_section FOREIGN KEY (section_id) REFERENCES md_section(id),
    CONSTRAINT fk_md_table_waiter FOREIGN KEY (waiter_id) REFERENCES md_waiters(id)
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS md_table_unit (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    store_id BIGINT,
    table_id BIGINT,
    section_id BIGINT,
    table_code VARCHAR(50),
    floor_no VARCHAR(30),
    seating_capacity INT DEFAULT 0,
    table_status VARCHAR(20) DEFAULT 'Available',
    created_at DATETIME DEFAULT CURRENT_TIMESTAMP,
    modified_at VARCHAR(30),
    created_by VARCHAR(100),
    modified_by VARCHAR(100),
    CONSTRAINT chk_md_table_unit_status CHECK (table_status IN
        ('Available','Occupied','Reserved','Cleaning','Billing','Blocked','KOT Printed')),
    CONSTRAINT fk_md_table_unit_table FOREIGN KEY (table_id) REFERENCES md_table(id),
    CONSTRAINT fk_md_table_unit_section FOREIGN KEY (section_id) REFERENCES md_section(id)
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS md_subtable (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    store_id BIGINT,
    table_id BIGINT,
    parent_code VARCHAR(50),
    sub_code VARCHAR(50),
    suffix VARCHAR(10),
    table_status VARCHAR(20) DEFAULT 'Occupied',
    created_at DATETIME DEFAULT CURRENT_TIMESTAMP,
    modified_at VARCHAR(30),
    created_by VARCHAR(100),
    modified_by VARCHAR(100),
    CONSTRAINT chk_md_subtable_status CHECK (table_status IN
        ('Available','Occupied','Reserved','Cleaning','Billing','Blocked','KOT Printed')),
    CONSTRAINT fk_md_subtable_table FOREIGN KEY (table_id) REFERENCES md_table(id)
) ENGINE=InnoDB;

-- =====================================================================
-- TRANSACTION TABLES (td_)
-- =====================================================================

CREATE TABLE IF NOT EXISTS td_assign_waiter (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    store_id BIGINT,
    outlet_id BIGINT,
    waiter_id BIGINT,
    waiter_name VARCHAR(150),
    created_at DATETIME DEFAULT CURRENT_TIMESTAMP,
    modified_at VARCHAR(30),
    created_by VARCHAR(100),
    modified_by VARCHAR(100),
    CONSTRAINT fk_td_assign_waiter_waiter FOREIGN KEY (waiter_id) REFERENCES md_waiters(id)
) ENGINE=InnoDB;

-- A running (open) table order - the live bill before payment.
CREATE TABLE IF NOT EXISTS td_running_order (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    store_id BIGINT,
    outlet_id BIGINT,
    table_code VARCHAR(50),
    section VARCHAR(150),
    waiter_id BIGINT,
    order_type VARCHAR(30),
    customer_phone VARCHAR(30),
    cashier VARCHAR(100),
    order_note TEXT,
    merged_tables TEXT,
    bill_seq_no BIGINT,                 -- bill number reserved when the bill was printed
    bill_discount DOUBLE DEFAULT 0,     -- whole-bill discount typed against the table
    bill_discount_type VARCHAR(5),      -- 'A' = flat amount, else percentage
    status VARCHAR(20) NOT NULL DEFAULT 'RUNNING',
    created_at DATETIME DEFAULT CURRENT_TIMESTAMP,
    modified_at VARCHAR(30),
    created_by VARCHAR(100),
    modified_by VARCHAR(100)
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS td_running_order_items (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    running_order_id BIGINT,
    product_id BIGINT,
    product_name VARCHAR(255),
    quantity DOUBLE DEFAULT 1,
    rate DOUBLE DEFAULT 0,
    cgst_rate DOUBLE DEFAULT 0,
    sgst_rate DOUBLE DEFAULT 0,
    vat_rate DOUBLE DEFAULT 0,
    igst_rate DOUBLE DEFAULT 0,
    discount DOUBLE DEFAULT 0,
    discount_type VARCHAR(5),
    kot_printed TINYINT NOT NULL DEFAULT 0,
    kot_qty DOUBLE NOT NULL DEFAULT 0,  -- quantity already sent to the kitchen
    created_at DATETIME DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT fk_td_running_order_items_order FOREIGN KEY (running_order_id) REFERENCES td_running_order(id)
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS td_purchase (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    store_id BIGINT,
    outlet_id BIGINT,
    transaction_id VARCHAR(50),
    purchase_dt VARCHAR(30),
    supp_id BIGINT,
    product_id BIGINT,
    batch_no VARCHAR(100),
    expiry_dt VARCHAR(30),
    quantity DOUBLE,
    purchase_price DOUBLE,
    purchase_cgst DOUBLE DEFAULT 0,
    purchase_sgst DOUBLE DEFAULT 0,
    purchase_igst DOUBLE DEFAULT 0,
    purchase_vat DOUBLE DEFAULT 0,
    purchase_discount DOUBLE DEFAULT 0,
    created_at DATETIME DEFAULT CURRENT_TIMESTAMP,
    created_by VARCHAR(100),
    KEY idx_td_purchase_product (product_id),
    KEY idx_td_purchase_supplier (supp_id),
    CONSTRAINT fk_td_purchase_supplier FOREIGN KEY (supp_id) REFERENCES md_supplier(id),
    CONSTRAINT fk_td_purchase_product FOREIGN KEY (product_id) REFERENCES md_products(id)
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS td_purchase_return (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    store_id BIGINT,
    outlet_id BIGINT,
    purchase_id BIGINT,
    return_id VARCHAR(50),
    return_dt VARCHAR(30),
    quantity DOUBLE,
    adjust_price DOUBLE,
    ret_cgst DOUBLE DEFAULT 0,
    ret_sgst DOUBLE DEFAULT 0,
    ret_igst DOUBLE DEFAULT 0,
    ret_vat DOUBLE DEFAULT 0,
    ret_discount DOUBLE DEFAULT 0,
    remarks TEXT,
    created_at DATETIME DEFAULT CURRENT_TIMESTAMP,
    created_by VARCHAR(100),
    CONSTRAINT fk_td_purchase_return_purchase FOREIGN KEY (purchase_id) REFERENCES td_purchase(id)
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS td_write_off (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    store_id BIGINT,
    outlet_id BIGINT,
    trans_id VARCHAR(50),
    trans_dt VARCHAR(30),
    prod_id BIGINT,
    quantity DOUBLE,
    write_off_price DOUBLE,
    created_at DATETIME DEFAULT CURRENT_TIMESTAMP,
    created_by VARCHAR(100),
    CONSTRAINT fk_td_write_off_product FOREIGN KEY (prod_id) REFERENCES md_products(id)
) ENGINE=InnoDB;

-- Bill-display settings a bill was made under: one row per DISTINCT combination,
-- shared by every bill made under it. Written once, never edited.
CREATE TABLE IF NOT EXISTS td_bill_settings (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    hsn_code TINYINT NOT NULL DEFAULT 0,
    product_serial_number TINYINT NOT NULL DEFAULT 1,
    time_on_bill TINYINT NOT NULL DEFAULT 1,
    customer_details VARCHAR(30) NOT NULL DEFAULT 'ONLY_MOBILE',
    customer_address_printing TINYINT NOT NULL DEFAULT 0,
    total_amount_font_size VARCHAR(20) NOT NULL DEFAULT 'REGULAR',
    round_off TINYINT NOT NULL DEFAULT 0,
    amount_in_words TINYINT NOT NULL DEFAULT 0,
    tax_enabled TINYINT NOT NULL DEFAULT 1,
    discount_pre_tax TINYINT NOT NULL DEFAULT 1,
    inclusive TINYINT NOT NULL DEFAULT 0,
    itemwise_discount TINYINT NOT NULL DEFAULT 1,
    UNIQUE KEY uq_td_bill_settings_combo (
        hsn_code, product_serial_number, time_on_bill, customer_details,
        customer_address_printing, total_amount_font_size, round_off,
        amount_in_words, tax_enabled, discount_pre_tax, inclusive, itemwise_discount
    )
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS td_bills (
    receipt_no BIGINT AUTO_INCREMENT PRIMARY KEY,
    store_id BIGINT,
    outlet_id BIGINT,
    bill_number VARCHAR(50),
    bill_seq_no BIGINT,
    bill_date VARCHAR(30),
    bill_date_time VARCHAR(30),
    customer_id BIGINT,
    operator_id BIGINT,
    waiter_id BIGINT,
    table_number VARCHAR(50),
    table_section VARCHAR(150),
    order_type VARCHAR(30),
    service_charge_amount DOUBLE DEFAULT 0,
    -- 'CASH SPLIT' = settled across more than one mode; read td_payments for the parts.
    bill_type VARCHAR(20),
    settings_id BIGINT,
    tot_price DOUBLE DEFAULT 0,
    tot_discount_amount DOUBLE DEFAULT 0,
    tot_discount_percentage DOUBLE DEFAULT 0,
    discount_flag TINYINT NOT NULL DEFAULT 0,
    discount_type VARCHAR(5),
    tot_cgst_amount DOUBLE DEFAULT 0,
    tot_sgst_amount DOUBLE DEFAULT 0,
    tot_igst_amount DOUBLE DEFAULT 0,
    tot_vat_amount DOUBLE DEFAULT 0,
    tot_other_charges_amount DOUBLE DEFAULT 0,
    parcel_charge_amount DOUBLE DEFAULT 0,
    tot_round_off_amount DOUBLE DEFAULT 0,
    net_amount DOUBLE DEFAULT 0,
    amount_in_words TEXT,
    gst_flag TINYINT NOT NULL DEFAULT 0,
    vat_flag TINYINT NOT NULL DEFAULT 0,
    is_mrp_billing TINYINT NOT NULL DEFAULT 0,
    is_return_bill TINYINT NOT NULL DEFAULT 0,
    is_duplicate TINYINT NOT NULL DEFAULT 0,
    is_voided TINYINT NOT NULL DEFAULT 0,
    bill_status VARCHAR(20) DEFAULT 'DRAFT',
    created_at DATETIME DEFAULT CURRENT_TIMESTAMP,
    modified_at VARCHAR(30),
    created_by VARCHAR(100),
    modified_by VARCHAR(100),
    KEY idx_td_bills_store_outlet (store_id, outlet_id),
    KEY idx_td_bills_customer (customer_id),
    KEY idx_td_bills_date_seq (bill_date, bill_seq_no),
    KEY idx_td_bills_seq (bill_seq_no),
    KEY idx_td_bills_date_table (bill_date, table_number),
    CONSTRAINT chk_td_bills_type CHECK (bill_type IN ('CASH','CREDIT','CARD','ONLINE','CASH SPLIT','VOID')),
    CONSTRAINT chk_td_bills_status CHECK (bill_status IN ('DRAFT','COMPLETED','CANCELLED')),
    CONSTRAINT fk_td_bills_settings FOREIGN KEY (settings_id) REFERENCES td_bill_settings(id),
    CONSTRAINT fk_td_bills_customer FOREIGN KEY (customer_id) REFERENCES md_customers(id),
    CONSTRAINT fk_td_bills_operator FOREIGN KEY (operator_id) REFERENCES md_users(id),
    CONSTRAINT fk_td_bills_waiter FOREIGN KEY (waiter_id) REFERENCES md_waiters(id)
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS td_bill_items (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    store_id BIGINT,
    receipt_no BIGINT,
    trans_dt VARCHAR(30),
    bill_id BIGINT,
    product_id BIGINT,
    product_name VARCHAR(255),          -- what the line was SOLD as
    batch_id BIGINT,
    quantity DOUBLE,
    unit_id BIGINT,
    rate DOUBLE,
    item_subtotal DOUBLE,
    discount_amount DOUBLE DEFAULT 0,
    discount_percentage DOUBLE DEFAULT 0,
    cgst_rate DOUBLE DEFAULT 0,
    sgst_rate DOUBLE DEFAULT 0,
    igst_rate DOUBLE DEFAULT 0,
    vat_rate DOUBLE DEFAULT 0,
    cgst_amount DOUBLE DEFAULT 0,
    sgst_amount DOUBLE DEFAULT 0,
    igst_amount DOUBLE DEFAULT 0,
    vat_amount DOUBLE DEFAULT 0,
    item_total DOUBLE,
    created_at DATETIME DEFAULT CURRENT_TIMESTAMP,
    modified_at VARCHAR(30),
    created_by VARCHAR(100),
    modified_by VARCHAR(100),
    KEY idx_td_bill_items_bill (bill_id),
    KEY idx_td_bill_items_product (product_id),
    CONSTRAINT fk_td_bill_items_bill FOREIGN KEY (bill_id) REFERENCES td_bills(receipt_no),
    CONSTRAINT fk_td_bill_items_product FOREIGN KEY (product_id) REFERENCES md_products(id),
    CONSTRAINT fk_td_bill_items_batch FOREIGN KEY (batch_id) REFERENCES md_batch_stock(id),
    CONSTRAINT fk_td_bill_items_unit FOREIGN KEY (unit_id) REFERENCES md_units(id)
) ENGINE=InnoDB;

-- A deleted bill, kept as billed: same columns as td_bills, no foreign keys
-- (the bill may outlive the customer/operator it named), receipt_no not generated.
CREATE TABLE IF NOT EXISTS td_bills_delete (
    receipt_no BIGINT PRIMARY KEY,
    store_id BIGINT,
    outlet_id BIGINT,
    bill_number VARCHAR(50),
    bill_seq_no BIGINT,
    bill_date VARCHAR(30),
    bill_date_time VARCHAR(30),
    customer_id BIGINT,
    operator_id BIGINT,
    waiter_id BIGINT,
    table_number VARCHAR(50),
    table_section VARCHAR(150),
    order_type VARCHAR(30),
    service_charge_amount DOUBLE DEFAULT 0,
    bill_type VARCHAR(20),
    settings_id BIGINT,
    tot_price DOUBLE DEFAULT 0,
    tot_discount_amount DOUBLE DEFAULT 0,
    tot_discount_percentage DOUBLE DEFAULT 0,
    discount_flag TINYINT NOT NULL DEFAULT 0,
    discount_type VARCHAR(5),
    tot_cgst_amount DOUBLE DEFAULT 0,
    tot_sgst_amount DOUBLE DEFAULT 0,
    tot_igst_amount DOUBLE DEFAULT 0,
    tot_vat_amount DOUBLE DEFAULT 0,
    tot_other_charges_amount DOUBLE DEFAULT 0,
    parcel_charge_amount DOUBLE DEFAULT 0,
    tot_round_off_amount DOUBLE DEFAULT 0,
    net_amount DOUBLE DEFAULT 0,
    amount_in_words TEXT,
    gst_flag TINYINT NOT NULL DEFAULT 0,
    vat_flag TINYINT NOT NULL DEFAULT 0,
    is_mrp_billing TINYINT NOT NULL DEFAULT 0,
    is_return_bill TINYINT NOT NULL DEFAULT 0,
    is_duplicate TINYINT NOT NULL DEFAULT 0,
    is_voided TINYINT NOT NULL DEFAULT 0,
    bill_status VARCHAR(20) DEFAULT 'DRAFT',
    created_at DATETIME DEFAULT CURRENT_TIMESTAMP,
    modified_at VARCHAR(30),
    created_by VARCHAR(100),
    modified_by VARCHAR(100),
    KEY idx_td_bills_delete_date (bill_date),
    CONSTRAINT chk_td_bills_delete_type CHECK (bill_type IN ('CASH','CREDIT','CARD','ONLINE','CASH SPLIT','VOID')),
    CONSTRAINT chk_td_bills_delete_status CHECK (bill_status IN ('DRAFT','COMPLETED','CANCELLED'))
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS td_bill_items_delete (
    id BIGINT PRIMARY KEY,
    store_id BIGINT,
    receipt_no BIGINT,
    trans_dt VARCHAR(30),
    bill_id BIGINT,
    product_id BIGINT,
    product_name VARCHAR(255),
    batch_id BIGINT,
    quantity DOUBLE,
    unit_id BIGINT,
    rate DOUBLE,
    item_subtotal DOUBLE,
    discount_amount DOUBLE DEFAULT 0,
    discount_percentage DOUBLE DEFAULT 0,
    cgst_rate DOUBLE DEFAULT 0,
    sgst_rate DOUBLE DEFAULT 0,
    igst_rate DOUBLE DEFAULT 0,
    vat_rate DOUBLE DEFAULT 0,
    cgst_amount DOUBLE DEFAULT 0,
    sgst_amount DOUBLE DEFAULT 0,
    igst_amount DOUBLE DEFAULT 0,
    vat_amount DOUBLE DEFAULT 0,
    item_total DOUBLE,
    created_at DATETIME DEFAULT CURRENT_TIMESTAMP,
    modified_at VARCHAR(30),
    created_by VARCHAR(100),
    modified_by VARCHAR(100),
    KEY idx_td_bill_items_delete_bill (bill_id)
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS td_payments (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    store_id BIGINT,
    receipt_no BIGINT,
    bill_id BIGINT,
    payment_mode VARCHAR(10),
    amount_paid DOUBLE DEFAULT 0,
    change_amount DOUBLE DEFAULT 0,
    upi_transaction_id VARCHAR(100),
    card_last_four VARCHAR(4),
    cheque_number VARCHAR(50),
    payment_status VARCHAR(10) DEFAULT 'PENDING',
    balance_amount DOUBLE DEFAULT 0,
    payment_date VARCHAR(30),
    cust_name VARCHAR(255),
    cust_gstin VARCHAR(30),
    cust_phone VARCHAR(30),
    cust_id BIGINT,
    created_at DATETIME DEFAULT CURRENT_TIMESTAMP,
    created_by VARCHAR(100),
    modified_by VARCHAR(100),
    KEY idx_td_payments_bill (bill_id),
    CONSTRAINT chk_td_payments_mode CHECK (payment_mode IN ('CASH','UPI','CARD','CHEQUE','ONLINE','CREDIT')),
    CONSTRAINT chk_td_payments_status CHECK (payment_status IN ('PENDING','PARTIAL','COMPLETED','FAILED')),
    CONSTRAINT fk_td_payments_bill FOREIGN KEY (bill_id) REFERENCES td_bills(receipt_no),
    CONSTRAINT fk_td_payments_customer FOREIGN KEY (cust_id) REFERENCES md_customers(id)
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS td_sale_returns (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    original_bill_id BIGINT,
    return_bill_number VARCHAR(50) UNIQUE,
    bill_seq_no BIGINT,                 -- shared counter with sales and credit recoveries
    return_date VARCHAR(30),
    return_time VARCHAR(30),
    operator_id BIGINT,
    total_return_amount DOUBLE DEFAULT 0,
    return_status VARCHAR(10) DEFAULT 'PENDING',
    return_reason TEXT,
    created_at DATETIME DEFAULT CURRENT_TIMESTAMP,
    modified_at VARCHAR(30),
    created_by VARCHAR(100),
    modified_by VARCHAR(100),
    KEY idx_td_sale_returns_original (original_bill_id),
    KEY idx_td_sale_returns_date_seq (return_date, bill_seq_no),
    CONSTRAINT chk_td_sale_returns_status CHECK (return_status IN ('PENDING','APPROVED','COMPLETED','REJECTED')),
    CONSTRAINT fk_td_sale_returns_bill FOREIGN KEY (original_bill_id) REFERENCES td_bills(receipt_no),
    CONSTRAINT fk_td_sale_returns_operator FOREIGN KEY (operator_id) REFERENCES md_users(id)
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS td_return_items (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    return_id BIGINT,
    bill_item_id BIGINT,
    product_id BIGINT,
    return_quantity DOUBLE,
    return_amount DOUBLE,
    created_at DATETIME DEFAULT CURRENT_TIMESTAMP,
    created_by VARCHAR(100),
    modified_by VARCHAR(100),
    CONSTRAINT fk_td_return_items_return FOREIGN KEY (return_id) REFERENCES td_sale_returns(id),
    CONSTRAINT fk_td_return_items_item FOREIGN KEY (bill_item_id) REFERENCES td_bill_items(id),
    CONSTRAINT fk_td_return_items_product FOREIGN KEY (product_id) REFERENCES md_products(id)
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS td_stock_transactions (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    product_id BIGINT,
    batch_id BIGINT,
    transaction_type VARCHAR(20),
    stock_flow VARCHAR(3),              -- 'IN' | 'OUT': which way the count moved
    quantity DOUBLE,
    reference_number VARCHAR(50),
    transaction_date VARCHAR(30),
    notes TEXT,
    created_at DATETIME DEFAULT CURRENT_TIMESTAMP,
    created_by VARCHAR(100),
    modified_by VARCHAR(100),
    KEY idx_td_stock_transactions_product (product_id),
    CONSTRAINT chk_td_stock_type CHECK (transaction_type IN ('PURCHASE','SALE','RETURN','ADJUSTMENT','DAMAGE_WRITEOFF')),
    CONSTRAINT chk_td_stock_flow CHECK (stock_flow IN ('IN','OUT')),
    CONSTRAINT fk_td_stock_product FOREIGN KEY (product_id) REFERENCES md_products(id),
    CONSTRAINT fk_td_stock_batch FOREIGN KEY (batch_id) REFERENCES md_batch_stock(id)
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS td_customer_ledger (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    customer_id BIGINT,
    bill_id BIGINT,
    payment_id BIGINT,
    transaction_type VARCHAR(6),
    amount DOUBLE,
    balance DOUBLE,
    transaction_date VARCHAR(30),
    created_at DATETIME DEFAULT CURRENT_TIMESTAMP,
    created_by VARCHAR(100),
    modified_by VARCHAR(100),
    KEY idx_td_customer_ledger_customer (customer_id),
    CONSTRAINT chk_td_ledger_type CHECK (transaction_type IN ('DEBIT','CREDIT')),
    CONSTRAINT fk_td_ledger_customer FOREIGN KEY (customer_id) REFERENCES md_customers(id),
    CONSTRAINT fk_td_ledger_bill FOREIGN KEY (bill_id) REFERENCES td_bills(receipt_no),
    CONSTRAINT fk_td_ledger_payment FOREIGN KEY (payment_id) REFERENCES td_payments(id)
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS td_advance_payments (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    customer_id BIGINT,
    receipt_number VARCHAR(50),
    bill_seq_no BIGINT,                 -- shared counter with sales and sale returns
    advance_amount DOUBLE,
    remaining_balance DOUBLE,
    payment_date VARCHAR(30),
    payment_mode VARCHAR(20),
    notes TEXT,
    created_at DATETIME DEFAULT CURRENT_TIMESTAMP,
    modified_at VARCHAR(30),
    created_by VARCHAR(100),
    modified_by VARCHAR(100),
    CONSTRAINT fk_td_advance_customer FOREIGN KEY (customer_id) REFERENCES md_customers(id)
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS td_kot (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    bill_id BIGINT,
    running_order_id BIGINT,
    kot_number VARCHAR(50),
    table_number VARCHAR(50),
    waiter_id BIGINT,
    kot_date VARCHAR(30),
    kot_time VARCHAR(30),
    status VARCHAR(10) DEFAULT 'OPEN',
    created_at DATETIME DEFAULT CURRENT_TIMESTAMP,
    modified_at VARCHAR(30),
    created_by VARCHAR(100),
    modified_by VARCHAR(100),
    KEY idx_td_kot_bill (bill_id),
    CONSTRAINT chk_td_kot_status CHECK (status IN ('OPEN','RECEIVED','PREPARING','READY','SERVED','CLOSED','CANCELLED')),
    CONSTRAINT fk_td_kot_bill FOREIGN KEY (bill_id) REFERENCES td_bills(receipt_no),
    CONSTRAINT fk_td_kot_waiter FOREIGN KEY (waiter_id) REFERENCES md_waiters(id)
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS td_kot_items (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    kot_id BIGINT,
    product_id BIGINT,
    quantity DOUBLE,
    special_instructions TEXT,
    status VARCHAR(10) DEFAULT 'PENDING',
    created_at DATETIME DEFAULT CURRENT_TIMESTAMP,
    modified_at VARCHAR(30),
    created_by VARCHAR(100),
    modified_by VARCHAR(100),
    KEY idx_td_kot_items_kot (kot_id),
    CONSTRAINT chk_td_kot_items_status CHECK (status IN ('PENDING','COMPLETE','CANCELLED','PREPARED','DELIVERED')),
    CONSTRAINT fk_td_kot_items_kot FOREIGN KEY (kot_id) REFERENCES td_kot(id),
    CONSTRAINT fk_td_kot_items_product FOREIGN KEY (product_id) REFERENCES md_products(id)
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS td_bill_prints (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    bill_id BIGINT,
    print_type VARCHAR(10),
    print_date VARCHAR(30),
    printer_name VARCHAR(150),
    created_by VARCHAR(100),
    modified_by VARCHAR(100),
    CONSTRAINT chk_td_bill_prints_type CHECK (print_type IN ('ORIGINAL','DUPLICATE','REPRINT')),
    CONSTRAINT fk_td_bill_prints_bill FOREIGN KEY (bill_id) REFERENCES td_bills(receipt_no)
) ENGINE=InnoDB;

SET FOREIGN_KEY_CHECKS = 1;

-- =====================================================================
-- TRIGGERS - fill a missing store_id from md_registration (verified store first)
-- =====================================================================

DELIMITER $$

CREATE TRIGGER trg_products_store_id BEFORE INSERT ON md_products
FOR EACH ROW
BEGIN
    IF NEW.store_id IS NULL THEN
        SET NEW.store_id = COALESCE(
            (SELECT store_id FROM md_registration WHERE verify_flag = 1 ORDER BY store_id LIMIT 1),
            (SELECT store_id FROM md_registration ORDER BY store_id LIMIT 1));
    END IF;
END$$

CREATE TRIGGER trg_product_rates_store_id BEFORE INSERT ON md_product_rates
FOR EACH ROW
BEGIN
    IF NEW.store_id IS NULL THEN
        SET NEW.store_id = COALESCE(
            (SELECT store_id FROM md_registration WHERE verify_flag = 1 ORDER BY store_id LIMIT 1),
            (SELECT store_id FROM md_registration ORDER BY store_id LIMIT 1));
    END IF;
END$$

DELIMITER ;

-- =====================================================================
-- SEED DATA - printers (what onCreate lays down)
-- BILL = WIFI, KOT = LAN, BARCODE = LAN selected; BLUETOOTH / USB unselected.
-- =====================================================================

INSERT IGNORE INTO md_printer (sl_no, printer_purpose, printer_type, is_selected) VALUES
    (1, 'BILL', 'WIFI', 1),
    (2, 'KOT', 'LAN', 1),
    (3, 'BARCODE', 'LAN', 1),
    (4, 'BILL', 'BLUETOOTH', 0),
    (5, 'BILL', 'USB', 0),
    (6, 'KOT', 'BLUETOOTH', 0),
    (7, 'KOT', 'USB', 0),
    (8, 'BARCODE', 'BLUETOOTH', 0),
    (9, 'BARCODE', 'USB', 0);
