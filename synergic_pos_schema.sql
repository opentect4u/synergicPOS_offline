BEGIN TRANSACTION;
CREATE TABLE android_metadata (locale TEXT);
INSERT INTO "android_metadata" VALUES('en_US');
CREATE TABLE md_app_settings (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                store_id INTEGER,
                outlet_id INTEGER,
                device_id TEXT,
                setting_name TEXT,
                setting_value TEXT,
                setting_type TEXT CHECK(setting_type IN ('G','B','T','I','A')),
                created_at TEXT DEFAULT (datetime('now','localtime')),
                modified_at TEXT,
                created_by TEXT,
                modified_by TEXT
            );
INSERT INTO "md_app_settings" VALUES(1,NULL,NULL,NULL,'master_password','$2a$10$vyoKPunV07oiE4W.HZIayugYpqI.WcUtK8kgbM8.GFwvYijpWPTIm','A','2026-12-07 12:48:19',NULL,NULL,NULL);
CREATE TABLE md_batch_stock (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                store_id INTEGER,
                outlet_id INTEGER,
                product_id INTEGER,
                batch_no TEXT,
                mfg_date TEXT,
                expiry_date TEXT,
                current_quantity REAL DEFAULT 0,
                last_stock_update TEXT,
                created_at TEXT DEFAULT (datetime('now','localtime')),
                modified_at TEXT,
                created_by TEXT,
                modified_by TEXT,
                FOREIGN KEY(product_id) REFERENCES md_products(id)
            );
CREATE TABLE md_captions (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                store_id INTEGER,
                caption_number INTEGER CHECK(caption_number BETWEEN 1 AND 10),
                caption_text TEXT,
                font_size TEXT CHECK(font_size IN ('SMALL','MEDIUM','BIG','EXTRA_LARGE')),
                is_bold INTEGER NOT NULL DEFAULT 0,
                is_enabled INTEGER NOT NULL DEFAULT 1,
                caption_type TEXT CHECK(caption_type IN ('BILL','DUPLICATE','CREDIT','CANCELLED')),
                created_at TEXT DEFAULT (datetime('now','localtime')),
                modified_at TEXT,
                created_by TEXT,
                modified_by TEXT
            );
CREATE TABLE md_category (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                store_id INTEGER,
                category_name TEXT,
                category_image BLOB,
                created_at TEXT DEFAULT (datetime('now','localtime')),
                modified_at TEXT,
                created_by TEXT,
                modified_by TEXT
            , kot_printer_sl_no INTEGER);
CREATE TABLE md_charges (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                store_id INTEGER,
                charge_name TEXT NOT NULL,
                percentage REAL NOT NULL DEFAULT 0,
                -- Whether [percentage] is read as a percentage or as rupees.
                charge_type TEXT DEFAULT 'PERCENTAGE',
                -- Which order modes the charge applies to, as a comma list of
                -- ChargeDao.Mode names. See ChargeDao.amountsOn.
                applicability TEXT DEFAULT 'BOTH',
                -- Extra Charge or the shop's one Parcel Charge - ChargeDao.Kind.
                charge_kind TEXT DEFAULT 'EXTRA',
                is_enabled INTEGER NOT NULL DEFAULT 1,
                is_active INTEGER NOT NULL DEFAULT 1,
                created_at TEXT DEFAULT (datetime('now','localtime')),
                modified_at TEXT,
                created_by TEXT,
                modified_by TEXT
            );
CREATE TABLE md_customers (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                store_id INTEGER,
                outlet_id INTEGER,
                customer_name TEXT,
                customer_address TEXT,
                phone_number TEXT,
                customer_type TEXT CHECK(customer_type IN ('N','R','H')) DEFAULT 'N',
                dob TEXT,
                dom TEXT,
                gstin TEXT,
                credit_enabled INTEGER NOT NULL DEFAULT 0,
                credit_limit REAL DEFAULT 0,
                credit_days INTEGER DEFAULT 0,
                balance_amount REAL DEFAULT 0,
                created_at TEXT DEFAULT (datetime('now','localtime')),
                modified_at TEXT,
                created_by TEXT,
                modified_by TEXT
            );
CREATE TABLE md_description (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                store_id INTEGER,
                outlet_id INTEGER,
                description_name TEXT,
                description_type TEXT CHECK(description_type IN ('RECEIPT','PAYMENT')),
                description_id_auto TEXT,
                created_at TEXT DEFAULT (datetime('now','localtime')),
                modified_at TEXT,
                created_by TEXT,
                modified_by TEXT
            );
CREATE TABLE md_footers (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                store_id INTEGER,
                footer_number INTEGER CHECK(footer_number BETWEEN 1 AND 10),
                footer_text TEXT,
                font_size TEXT CHECK(font_size IN ('SMALL','MEDIUM','BIG','EXTRA_LARGE')),
                is_bold INTEGER NOT NULL DEFAULT 0,
                is_enabled INTEGER NOT NULL DEFAULT 1,
                footer_type TEXT CHECK(footer_type IN ('BILL','KOT')),
                created_at TEXT DEFAULT (datetime('now','localtime')),
                modified_at TEXT,
                created_by TEXT,
                modified_by TEXT
            );
CREATE TABLE md_headers (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                store_id INTEGER,
                header_number INTEGER CHECK(header_number BETWEEN 1 AND 10),
                header_text TEXT,
                font_size TEXT CHECK(font_size IN ('SMALL','MEDIUM','BIG','EXTRA_LARGE')),
                is_bold INTEGER NOT NULL DEFAULT 0,
                is_enabled INTEGER NOT NULL DEFAULT 1,
                header_type TEXT CHECK(header_type IN ('BILL','KOT')),
                created_at TEXT DEFAULT (datetime('now','localtime')),
                modified_at TEXT,
                created_by TEXT,
                modified_by TEXT
            );
CREATE TABLE md_logos (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                store_id INTEGER,
                logo_type TEXT CHECK(logo_type IN ('BILL_HEADER','BILL_FOOTER','KOT_HEADER','KOT_FOOTER')),
                logo_image BLOB,
                created_at TEXT DEFAULT (datetime('now','localtime')),
                modified_at TEXT,
                created_by TEXT,
                modified_by TEXT
            );
CREATE TABLE md_operating_printer (
                sl_no INTEGER PRIMARY KEY,
                printer_name TEXT,
                printer TEXT,
                value TEXT,
                print_flag INTEGER DEFAULT 0,
                default_flag INTEGER DEFAULT 0,
                paper_mm INTEGER DEFAULT 80
            );
CREATE TABLE md_printer (
                sl_no INTEGER PRIMARY KEY,
                printer_purpose TEXT,
                printer_type TEXT,
                printer_ip TEXT,
                paper_mm INTEGER,
                is_selected INTEGER DEFAULT 0
            );
INSERT INTO "md_printer" VALUES(1,'BILL','WIFI',NULL,NULL,1);
INSERT INTO "md_printer" VALUES(2,'KOT','LAN',NULL,NULL,1);
INSERT INTO "md_printer" VALUES(3,'BARCODE','LAN',NULL,NULL,1);
INSERT INTO "md_printer" VALUES(4,'BILL','BLUETOOTH',NULL,NULL,0);
INSERT INTO "md_printer" VALUES(5,'BILL','USB',NULL,NULL,0);
INSERT INTO "md_printer" VALUES(6,'KOT','BLUETOOTH',NULL,NULL,0);
INSERT INTO "md_printer" VALUES(7,'KOT','USB',NULL,NULL,0);
INSERT INTO "md_printer" VALUES(8,'BARCODE','BLUETOOTH',NULL,NULL,0);
INSERT INTO "md_printer" VALUES(9,'BARCODE','USB',NULL,NULL,0);
INSERT INTO "md_printer" VALUES(10,'KOT','WIFI',NULL,NULL,0);
INSERT INTO "md_printer" VALUES(11,'BARCODE','WIFI',NULL,NULL,0);
CREATE TABLE md_product_names (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                store_id INTEGER,
                product_id INTEGER NOT NULL,
                lang_code TEXT NOT NULL,
                regional_name TEXT,
                created_at TEXT DEFAULT (datetime('now','localtime')),
                modified_at TEXT,
                created_by TEXT,
                modified_by TEXT,
                UNIQUE(product_id, lang_code),
                FOREIGN KEY(product_id) REFERENCES md_products(id)
            );
CREATE TABLE md_product_rates (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                store_id INTEGER,
                outlet_id INTEGER,
                product_id INTEGER,
                sku TEXT,
                batch_no TEXT,
                rate_name TEXT,
                rate_name_id INTEGER,
                rate REAL,
                unit_id INTEGER,
                cgst_rate REAL,
                sgst_rate REAL,
                igst_rate REAL,
                vat_rate REAL,
                discount REAL DEFAULT 0,
                discount_type TEXT CHECK(discount_type IN ('P','A')),
                sale_price REAL,
                sell_price REAL,
                purchase_price REAL,
                "default" INTEGER DEFAULT 0,
                created_at TEXT DEFAULT (datetime('now','localtime')),
                modified_at TEXT,
                created_by TEXT,
                modified_by TEXT
            );
CREATE TABLE md_products (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                store_id INTEGER,
                product_name TEXT,
                sku TEXT,
                brand TEXT,
                hsn_code TEXT,
                stock_alert_qty REAL DEFAULT 0,
                bar_code TEXT,
                category_id INTEGER,
                product_image BLOB,
                created_at TEXT DEFAULT (datetime('now','localtime')),
                modified_at TEXT,
                created_by TEXT,
                modified_by TEXT, regional_name TEXT, food_type TEXT, spice_level TEXT, prep_time TEXT, availability TEXT,
                FOREIGN KEY(store_id) REFERENCES md_registration(store_id),
                FOREIGN KEY(category_id) REFERENCES md_category(id)
            );
CREATE TABLE md_qr (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                store_id INTEGER,
                outlet_id INTEGER,
                qr_code TEXT,
                created_at TEXT DEFAULT (datetime('now','localtime')),
                modified_at TEXT,
                created_by TEXT,
                modified_by TEXT
            );
CREATE TABLE md_rate_name (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                store_id INTEGER,
                rate_name TEXT NOT NULL,
                is_active INTEGER NOT NULL DEFAULT 1,
                created_at TEXT DEFAULT (datetime('now','localtime')),
                modified_at TEXT,
                created_by TEXT,
                modified_by TEXT
            );
CREATE TABLE md_registration (
                store_id INTEGER PRIMARY KEY AUTOINCREMENT,
                outlet_id INTEGER,
                store_name TEXT,
                address TEXT,
                phone_no TEXT,
                store_gstin TEXT,
                device_id TEXT,
                registration_dt TEXT,
                registration_upto TEXT,
                verify_flag INTEGER NOT NULL DEFAULT 0,
                verified_by TEXT,
                verified_at TEXT
            );
CREATE TABLE md_section (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                store_id INTEGER,
                outlet_id INTEGER,
                section_name TEXT NOT NULL,
                no_of_tables INTEGER DEFAULT 0,
                price_list_id INTEGER,
                service_charge REAL DEFAULT 0,
                is_active INTEGER NOT NULL DEFAULT 1,
                created_at TEXT DEFAULT (datetime('now','localtime')),
                modified_at TEXT,
                created_by TEXT,
                modified_by TEXT
            );
CREATE TABLE md_shifts (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                store_id INTEGER,
                shift_name TEXT,
                from_time TEXT,
                to_time TEXT,
                created_at TEXT DEFAULT (datetime('now','localtime')),
                modified_at TEXT,
                created_by TEXT,
                modified_by TEXT
            );
CREATE TABLE md_subtable (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                store_id INTEGER,
                table_id INTEGER,
                parent_code TEXT,
                sub_code TEXT,
                suffix TEXT,
                table_status TEXT CHECK(table_status IN
                    ('Available','Occupied','Reserved','Cleaning','Billing','Blocked','KOT Printed')) DEFAULT 'Occupied',
                created_at TEXT DEFAULT (datetime('now','localtime')),
                modified_at TEXT,
                created_by TEXT,
                modified_by TEXT,
                FOREIGN KEY(table_id) REFERENCES md_table(id)
            );
CREATE TABLE md_supplier (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                store_id INTEGER,
                sup_name TEXT,
                contact_person TEXT,
                sup_phone TEXT,
                sup_addr TEXT,
                sup_gstin TEXT,
                created_at TEXT DEFAULT (datetime('now','localtime')),
                modified_at TEXT,
                created_by TEXT,
                modified_by TEXT
            );
CREATE TABLE md_table (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                store_id INTEGER,
                outlet_id INTEGER,
                section_id INTEGER,
                no_of_tables INTEGER DEFAULT 0,
                from_table_no INTEGER,
                to_table_no INTEGER,
                table_code TEXT,
                floor_no TEXT,
                seating_capacity INTEGER DEFAULT 0,
                table_status TEXT CHECK(table_status IN
                    ('Available','Occupied','Reserved','Cleaning','Billing','Blocked','KOT Printed')) DEFAULT 'Available',
                waiter_id INTEGER,
                remarks TEXT,
                created_at TEXT DEFAULT (datetime('now','localtime')),
                modified_at TEXT,
                created_by TEXT,
                modified_by TEXT,
                FOREIGN KEY(section_id) REFERENCES md_section(id),
                FOREIGN KEY(waiter_id) REFERENCES md_waiters(id)
            );
CREATE TABLE md_table_unit (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                store_id INTEGER,
                table_id INTEGER,
                section_id INTEGER,
                table_code TEXT,
                floor_no TEXT,
                seating_capacity INTEGER DEFAULT 0,
                table_status TEXT CHECK(table_status IN
                    ('Available','Occupied','Reserved','Cleaning','Billing','Blocked','KOT Printed')) DEFAULT 'Available',
                created_at TEXT DEFAULT (datetime('now','localtime')),
                modified_at TEXT,
                created_by TEXT,
                modified_by TEXT,
                FOREIGN KEY(table_id) REFERENCES md_table(id),
                FOREIGN KEY(section_id) REFERENCES md_section(id)
            );
CREATE TABLE md_units (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                store_id INTEGER,
                unit_name TEXT,
                unit_symbol TEXT,
                fraction_flag INTEGER NOT NULL DEFAULT 0,
                created_at TEXT DEFAULT (datetime('now','localtime')),
                modified_at TEXT,
                created_by TEXT,
                modified_by TEXT
            );
CREATE TABLE md_users (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                store_id INTEGER,
                outlet_id INTEGER,
                user_id TEXT UNIQUE,
                password TEXT,
                user_name TEXT,
                phone_no TEXT,
                role TEXT CHECK(role IN ('S','A','G')),
                is_blocked INTEGER NOT NULL DEFAULT 0,
                created_at TEXT DEFAULT (datetime('now','localtime')),
                modified_at TEXT,
                created_by TEXT,
                modified_by TEXT, shift_id INTEGER, access_master INTEGER DEFAULT 0, access_settings INTEGER DEFAULT 0, access_reports INTEGER DEFAULT 0, access_about_app INTEGER DEFAULT 0,
                FOREIGN KEY(store_id) REFERENCES md_registration(store_id)
            );
CREATE TABLE md_version (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                version TEXT,
                last_updated_on TEXT
            );
CREATE TABLE md_waiters (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                store_id INTEGER,
                outlet_id INTEGER,
                waiter_name TEXT,
                table_no_from TEXT,
                table_no_to TEXT,
                created_at TEXT DEFAULT (datetime('now','localtime')),
                modified_at TEXT,
                created_by TEXT,
                modified_by TEXT
            );
CREATE TABLE td_advance_payments (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                customer_id INTEGER,
                receipt_number TEXT,
                advance_amount REAL,
                remaining_balance REAL,
                payment_date TEXT,
                payment_mode TEXT,
                notes TEXT,
                created_at TEXT DEFAULT (datetime('now','localtime')),
                modified_at TEXT,
                created_by TEXT,
                modified_by TEXT, bill_seq_no INTEGER,
                FOREIGN KEY(customer_id) REFERENCES md_customers(id)
            );
CREATE TABLE td_assign_waiter (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                store_id INTEGER,
                outlet_id INTEGER,
                waiter_id INTEGER,
                waiter_name TEXT,
                created_at TEXT DEFAULT (datetime('now','localtime')),
                modified_at TEXT,
                created_by TEXT,
                modified_by TEXT,
                FOREIGN KEY(waiter_id) REFERENCES md_waiters(id)
            );
CREATE TABLE td_bill_items (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                store_id INTEGER,
                receipt_no INTEGER,
                trans_dt TEXT,
                bill_id INTEGER,
                product_id INTEGER,
                -- What this line was SOLD as. The bill's own record of the name,
                -- not a pointer into a catalogue that may have moved on - see the
                -- note in onOpen. Nullable: bills written before it existed have
                -- none, and fall back to the join as they always did.
                product_name TEXT,
                batch_id INTEGER,
                quantity REAL,
                unit_id INTEGER,
                rate REAL,
                item_subtotal REAL,
                discount_amount REAL DEFAULT 0,
                discount_percentage REAL DEFAULT 0,
                cgst_rate REAL DEFAULT 0,
                sgst_rate REAL DEFAULT 0,
                igst_rate REAL DEFAULT 0,
                vat_rate REAL DEFAULT 0,
                cgst_amount REAL DEFAULT 0,
                sgst_amount REAL DEFAULT 0,
                igst_amount REAL DEFAULT 0,
                vat_amount REAL DEFAULT 0,
                item_total REAL,
                created_at TEXT DEFAULT (datetime('now','localtime')),
                modified_at TEXT,
                created_by TEXT,
                modified_by TEXT,
                FOREIGN KEY(bill_id) REFERENCES td_bills(receipt_no),
                FOREIGN KEY(product_id) REFERENCES md_products(id),
                FOREIGN KEY(batch_id) REFERENCES md_batch_stock(id),
                FOREIGN KEY(unit_id) REFERENCES md_units(id)
            );
CREATE TABLE td_bill_items_delete (
                id INTEGER PRIMARY KEY,
                store_id INTEGER,
                receipt_no INTEGER,
                trans_dt TEXT,
                bill_id INTEGER,
                product_id INTEGER,
                -- Carried over with the line it archives, so a cancelled bill still
                -- knows what it sold. See td_bill_items.
                product_name TEXT,
                batch_id INTEGER,
                quantity REAL,
                unit_id INTEGER,
                rate REAL,
                item_subtotal REAL,
                discount_amount REAL DEFAULT 0,
                discount_percentage REAL DEFAULT 0,
                cgst_rate REAL DEFAULT 0,
                sgst_rate REAL DEFAULT 0,
                igst_rate REAL DEFAULT 0,
                vat_rate REAL DEFAULT 0,
                cgst_amount REAL DEFAULT 0,
                sgst_amount REAL DEFAULT 0,
                igst_amount REAL DEFAULT 0,
                vat_amount REAL DEFAULT 0,
                item_total REAL,
                created_at TEXT DEFAULT (datetime('now','localtime')),
                modified_at TEXT,
                created_by TEXT,
                modified_by TEXT
            );
CREATE TABLE td_bill_prints (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                bill_id INTEGER,
                print_type TEXT CHECK(print_type IN ('ORIGINAL','DUPLICATE','REPRINT')),
                print_date TEXT,
                printer_name TEXT,
                created_by TEXT,
                modified_by TEXT,
                FOREIGN KEY(bill_id) REFERENCES td_bills(receipt_no)
            );
CREATE TABLE td_bill_settings (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                hsn_code INTEGER NOT NULL DEFAULT 0,
                product_serial_number INTEGER NOT NULL DEFAULT 1,
                time_on_bill INTEGER NOT NULL DEFAULT 1,
                customer_details TEXT NOT NULL DEFAULT 'ONLY_MOBILE',
                customer_address_printing INTEGER NOT NULL DEFAULT 0,
                total_amount_font_size TEXT NOT NULL DEFAULT 'REGULAR',
                round_off INTEGER NOT NULL DEFAULT 0,
                amount_in_words INTEGER NOT NULL DEFAULT 0,
                tax_enabled INTEGER NOT NULL DEFAULT 1,
                discount_pre_tax INTEGER NOT NULL DEFAULT 1,
                inclusive INTEGER NOT NULL DEFAULT 0,
                itemwise_discount INTEGER NOT NULL DEFAULT 1,
                UNIQUE(
                    hsn_code, product_serial_number, time_on_bill, customer_details,
                    customer_address_printing, total_amount_font_size, round_off,
                    amount_in_words, tax_enabled, discount_pre_tax, inclusive,
                    itemwise_discount
                )
            );
CREATE TABLE td_bills (
                receipt_no INTEGER PRIMARY KEY AUTOINCREMENT,
                store_id INTEGER,
                outlet_id INTEGER,
                bill_number TEXT,
                bill_seq_no INTEGER,
                bill_date TEXT,
                bill_date_time TEXT,
                customer_id INTEGER,
                operator_id INTEGER,
                waiter_id INTEGER,
                table_number TEXT,
                table_section TEXT,
                order_type TEXT,
                service_charge_amount REAL DEFAULT 0,
                -- SPLIT: settled across more than one mode, ₹100 in notes and ₹50 over
                -- UPI against one ₹150 bill. Naming it after whichever part happened to
                -- be entered first said the bill was a cash sale, which it was not -
                -- the modes and their amounts are the rows in td_payments, and this
                -- column says to go and read them.
                bill_type TEXT CHECK(bill_type IN ('CASH','CREDIT','CARD','ONLINE','CASH SPLIT','VOID')),
                settings_id INTEGER REFERENCES td_bill_settings(id),
                tot_price REAL DEFAULT 0,
                tot_discount_amount REAL DEFAULT 0,
                tot_discount_percentage REAL DEFAULT 0,
                discount_flag INTEGER NOT NULL DEFAULT 0,
                discount_type TEXT,
                tot_cgst_amount REAL DEFAULT 0,
                tot_sgst_amount REAL DEFAULT 0,
                tot_igst_amount REAL DEFAULT 0,
                tot_vat_amount REAL DEFAULT 0,
                tot_other_charges_amount REAL DEFAULT 0,
                parcel_charge_amount REAL DEFAULT 0,
                tot_round_off_amount REAL DEFAULT 0,
                net_amount REAL DEFAULT 0,
                amount_in_words TEXT,
                gst_flag INTEGER NOT NULL DEFAULT 0,
                vat_flag INTEGER NOT NULL DEFAULT 0,
                is_mrp_billing INTEGER NOT NULL DEFAULT 0,
                is_return_bill INTEGER NOT NULL DEFAULT 0,
                is_duplicate INTEGER NOT NULL DEFAULT 0,
                is_voided INTEGER NOT NULL DEFAULT 0,
                bill_status TEXT CHECK(bill_status IN ('DRAFT','COMPLETED','CANCELLED')) DEFAULT 'DRAFT',
                created_at TEXT DEFAULT (datetime('now','localtime')),
                modified_at TEXT,
                created_by TEXT,
                modified_by TEXT,
                FOREIGN KEY(customer_id) REFERENCES md_customers(id),
                FOREIGN KEY(operator_id) REFERENCES md_users(id),
                FOREIGN KEY(waiter_id) REFERENCES md_waiters(id)
            );
CREATE TABLE td_bills_delete (
                receipt_no INTEGER PRIMARY KEY,
                store_id INTEGER,
                outlet_id INTEGER,
                bill_number TEXT,
                bill_seq_no INTEGER,
                bill_date TEXT,
                bill_date_time TEXT,
                customer_id INTEGER,
                operator_id INTEGER,
                waiter_id INTEGER,
                table_number TEXT,
                table_section TEXT,
                order_type TEXT,
                service_charge_amount REAL DEFAULT 0,
                -- SPLIT: settled across more than one mode, ₹100 in notes and ₹50 over
                -- UPI against one ₹150 bill. Naming it after whichever part happened to
                -- be entered first said the bill was a cash sale, which it was not -
                -- the modes and their amounts are the rows in td_payments, and this
                -- column says to go and read them.
                bill_type TEXT CHECK(bill_type IN ('CASH','CREDIT','CARD','ONLINE','CASH SPLIT','VOID')),
                settings_id INTEGER REFERENCES td_bill_settings(id),
                tot_price REAL DEFAULT 0,
                tot_discount_amount REAL DEFAULT 0,
                tot_discount_percentage REAL DEFAULT 0,
                discount_flag INTEGER NOT NULL DEFAULT 0,
                discount_type TEXT,
                tot_cgst_amount REAL DEFAULT 0,
                tot_sgst_amount REAL DEFAULT 0,
                tot_igst_amount REAL DEFAULT 0,
                tot_vat_amount REAL DEFAULT 0,
                tot_other_charges_amount REAL DEFAULT 0,
                parcel_charge_amount REAL DEFAULT 0,
                tot_round_off_amount REAL DEFAULT 0,
                net_amount REAL DEFAULT 0,
                amount_in_words TEXT,
                gst_flag INTEGER NOT NULL DEFAULT 0,
                vat_flag INTEGER NOT NULL DEFAULT 0,
                is_mrp_billing INTEGER NOT NULL DEFAULT 0,
                is_return_bill INTEGER NOT NULL DEFAULT 0,
                is_duplicate INTEGER NOT NULL DEFAULT 0,
                is_voided INTEGER NOT NULL DEFAULT 0,
                bill_status TEXT CHECK(bill_status IN ('DRAFT','COMPLETED','CANCELLED')) DEFAULT 'DRAFT',
                created_at TEXT DEFAULT (datetime('now','localtime')),
                modified_at TEXT,
                created_by TEXT,
                modified_by TEXT
            );
CREATE TABLE td_customer_ledger (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                customer_id INTEGER,
                bill_id INTEGER,
                payment_id INTEGER,
                transaction_type TEXT CHECK(transaction_type IN ('DEBIT','CREDIT')),
                amount REAL,
                balance REAL,
                transaction_date TEXT,
                created_at TEXT DEFAULT (datetime('now','localtime')),
                created_by TEXT,
                modified_by TEXT,
                FOREIGN KEY(customer_id) REFERENCES md_customers(id),
                FOREIGN KEY(bill_id) REFERENCES td_bills(receipt_no),
                FOREIGN KEY(payment_id) REFERENCES td_payments(id)
            );
CREATE TABLE td_kot (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                bill_id INTEGER,
                running_order_id INTEGER,
                kot_number TEXT,
                table_number TEXT,
                waiter_id INTEGER,
                kot_date TEXT,
                kot_time TEXT,
                status TEXT CHECK(status IN ('OPEN','RECEIVED','PREPARING','READY','SERVED','CLOSED','CANCELLED')) DEFAULT 'OPEN',
                created_at TEXT DEFAULT (datetime('now','localtime')),
                modified_at TEXT,
                created_by TEXT,
                modified_by TEXT,
                FOREIGN KEY(bill_id) REFERENCES td_bills(receipt_no),
                FOREIGN KEY(waiter_id) REFERENCES md_waiters(id)
            );
CREATE TABLE td_kot_items (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                kot_id INTEGER,
                product_id INTEGER,
                quantity REAL,
                special_instructions TEXT,
                status TEXT CHECK(status IN ('PENDING','COMPLETE','CANCELLED','PREPARED','DELIVERED')) DEFAULT 'PENDING',
                created_at TEXT DEFAULT (datetime('now','localtime')),
                modified_at TEXT,
                created_by TEXT,
                modified_by TEXT,
                FOREIGN KEY(kot_id) REFERENCES td_kot(id),
                FOREIGN KEY(product_id) REFERENCES md_products(id)
            );
CREATE TABLE td_payments (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                store_id INTEGER,
                receipt_no INTEGER,
                bill_id INTEGER,
                payment_mode TEXT CHECK(payment_mode IN ('CASH','UPI','CARD','CHEQUE','ONLINE','CREDIT')),
                amount_paid REAL DEFAULT 0,
                change_amount REAL DEFAULT 0,
                upi_transaction_id TEXT,
                card_last_four TEXT,
                cheque_number TEXT,
                payment_status TEXT CHECK(payment_status IN ('PENDING','PARTIAL','COMPLETED','FAILED')) DEFAULT 'PENDING',
                balance_amount REAL DEFAULT 0,
                payment_date TEXT,
                cust_name TEXT,
                cust_gstin TEXT,
                cust_phone TEXT,
                cust_id INTEGER,
                created_at TEXT DEFAULT (datetime('now','localtime')),
                created_by TEXT,
                modified_by TEXT,
                FOREIGN KEY(bill_id) REFERENCES td_bills(receipt_no),
                FOREIGN KEY(cust_id) REFERENCES md_customers(id)
            );
CREATE TABLE td_purchase (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                store_id INTEGER,
                outlet_id INTEGER,
                transaction_id TEXT,
                purchase_dt TEXT,
                supp_id INTEGER,
                product_id INTEGER,
                batch_no TEXT,
                expiry_dt TEXT,
                quantity REAL,
                purchase_price REAL,
                purchase_cgst REAL DEFAULT 0,
                purchase_sgst REAL DEFAULT 0,
                purchase_igst REAL DEFAULT 0,
                purchase_vat REAL DEFAULT 0,
                purchase_discount REAL DEFAULT 0,
                created_at TEXT DEFAULT (datetime('now','localtime')),
                created_by TEXT,
                FOREIGN KEY(supp_id) REFERENCES md_supplier(id),
                FOREIGN KEY(product_id) REFERENCES md_products(id)
            );
CREATE TABLE td_purchase_return (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                store_id INTEGER,
                outlet_id INTEGER,
                purchase_id INTEGER,
                return_id TEXT,
                return_dt TEXT,
                quantity REAL,
                adjust_price REAL,
                ret_cgst REAL DEFAULT 0,
                ret_sgst REAL DEFAULT 0,
                ret_igst REAL DEFAULT 0,
                ret_vat REAL DEFAULT 0,
                ret_discount REAL DEFAULT 0,
                remarks TEXT,
                created_at TEXT DEFAULT (datetime('now','localtime')),
                created_by TEXT,
                FOREIGN KEY(purchase_id) REFERENCES td_purchase(id)
            );
CREATE TABLE td_return_items (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                return_id INTEGER,
                bill_item_id INTEGER,
                product_id INTEGER,
                return_quantity REAL,
                return_amount REAL,
                created_at TEXT DEFAULT (datetime('now','localtime')),
                created_by TEXT,
                modified_by TEXT,
                FOREIGN KEY(return_id) REFERENCES td_sale_returns(id),
                FOREIGN KEY(bill_item_id) REFERENCES td_bill_items(id),
                FOREIGN KEY(product_id) REFERENCES md_products(id)
            );
CREATE TABLE td_running_order (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                store_id INTEGER,
                outlet_id INTEGER,
                table_code TEXT,
                section TEXT,
                waiter_id INTEGER,
                order_type TEXT,
                customer_phone TEXT,
                cashier TEXT,
                order_note TEXT,
                merged_tables TEXT,
                status TEXT NOT NULL DEFAULT 'RUNNING',
                created_at TEXT DEFAULT (datetime('now','localtime')),
                modified_at TEXT,
                created_by TEXT,
                modified_by TEXT
            , bill_seq_no INTEGER, bill_discount REAL DEFAULT 0, bill_discount_type TEXT);
CREATE TABLE td_running_order_items (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                running_order_id INTEGER,
                product_id INTEGER,
                product_name TEXT,
                quantity REAL DEFAULT 1,
                rate REAL DEFAULT 0,
                cgst_rate REAL DEFAULT 0,
                sgst_rate REAL DEFAULT 0,
                vat_rate REAL DEFAULT 0,
                igst_rate REAL DEFAULT 0,
                kot_printed INTEGER NOT NULL DEFAULT 0,
                kot_qty REAL NOT NULL DEFAULT 0,
                created_at TEXT DEFAULT (datetime('now','localtime')), discount REAL DEFAULT 0, discount_type TEXT,
                FOREIGN KEY(running_order_id) REFERENCES td_running_order(id)
            );
CREATE TABLE td_sale_returns (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                original_bill_id INTEGER,
                return_bill_number TEXT UNIQUE,
                return_date TEXT,
                return_time TEXT,
                operator_id INTEGER,
                total_return_amount REAL DEFAULT 0,
                return_status TEXT CHECK(return_status IN ('PENDING','APPROVED','COMPLETED','REJECTED')) DEFAULT 'PENDING',
                return_reason TEXT,
                created_at TEXT DEFAULT (datetime('now','localtime')),
                modified_at TEXT,
                created_by TEXT,
                modified_by TEXT, bill_seq_no INTEGER,
                FOREIGN KEY(original_bill_id) REFERENCES td_bills(receipt_no),
                FOREIGN KEY(operator_id) REFERENCES md_users(id)
            );
CREATE TABLE td_stock_transactions (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                product_id INTEGER,
                batch_id INTEGER,
                transaction_type TEXT CHECK(transaction_type IN ('PURCHASE','SALE','RETURN','ADJUSTMENT','DAMAGE_WRITEOFF')),
                stock_flow TEXT CHECK(stock_flow IN ('IN','OUT')),
                quantity REAL,
                reference_number TEXT,
                transaction_date TEXT,
                notes TEXT,
                created_at TEXT DEFAULT (datetime('now','localtime')),
                created_by TEXT,
                modified_by TEXT,
                FOREIGN KEY(product_id) REFERENCES md_products(id),
                FOREIGN KEY(batch_id) REFERENCES md_batch_stock(id)
            );
CREATE TABLE td_write_off (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                store_id INTEGER,
                outlet_id INTEGER,
                trans_id TEXT,
                trans_dt TEXT,
                prod_id INTEGER,
                quantity REAL,
                write_off_price REAL,
                created_at TEXT DEFAULT (datetime('now','localtime')),
                created_by TEXT,
                FOREIGN KEY(prod_id) REFERENCES md_products(id)
            );
CREATE INDEX idx_md_products_category ON md_products(category_id);
CREATE INDEX idx_md_products_store ON md_products(store_id);
CREATE INDEX idx_md_product_rates_product ON md_product_rates(product_id);
CREATE INDEX idx_md_batch_stock_product ON md_batch_stock(product_id);
CREATE INDEX idx_td_purchase_product ON td_purchase(product_id);
CREATE INDEX idx_td_purchase_supplier ON td_purchase(supp_id);
CREATE INDEX idx_td_bills_store_outlet ON td_bills(store_id, outlet_id);
CREATE INDEX idx_td_bills_customer ON td_bills(customer_id);
CREATE INDEX idx_td_bill_items_bill ON td_bill_items(bill_id);
CREATE INDEX idx_td_bill_items_product ON td_bill_items(product_id);
CREATE INDEX idx_td_payments_bill ON td_payments(bill_id);
CREATE INDEX idx_td_stock_transactions_product ON td_stock_transactions(product_id);
CREATE INDEX idx_td_customer_ledger_customer ON td_customer_ledger(customer_id);
CREATE INDEX idx_td_kot_bill ON td_kot(bill_id);
CREATE INDEX idx_td_kot_items_kot ON td_kot_items(kot_id);
CREATE INDEX idx_td_bills_date_seq ON td_bills(bill_date, bill_seq_no);
CREATE INDEX idx_td_bills_seq ON td_bills(bill_seq_no);
CREATE INDEX idx_td_bills_date_table ON td_bills(bill_date, table_number);
CREATE INDEX idx_td_bills_delete_date ON td_bills_delete(bill_date);
CREATE INDEX idx_td_bill_items_delete_bill ON td_bill_items_delete(bill_id);
CREATE INDEX idx_td_sale_returns_original ON td_sale_returns(original_bill_id);
CREATE INDEX idx_td_running_order_items_order ON td_running_order_items(running_order_id);
CREATE INDEX idx_td_kot_running_order ON td_kot(running_order_id, status);
CREATE TRIGGER trg_product_rates_sku_from_id
AFTER INSERT ON md_product_rates
FOR EACH ROW
BEGIN
    UPDATE md_product_rates SET sku = NEW.id WHERE id = NEW.id;
END;
CREATE TRIGGER trg_products_sku_from_id
AFTER INSERT ON md_products
FOR EACH ROW
BEGIN
    UPDATE md_products SET sku = NEW.id WHERE id = NEW.id;
END;
CREATE TRIGGER trg_products_store_id
AFTER INSERT ON md_products
FOR EACH ROW WHEN NEW.store_id IS NULL
BEGIN
    UPDATE md_products SET store_id = COALESCE(
        (SELECT store_id FROM md_registration WHERE verify_flag = 1 ORDER BY store_id LIMIT 1),
        (SELECT store_id FROM md_registration ORDER BY store_id LIMIT 1)
    ) WHERE id = NEW.id;
END;
CREATE TRIGGER trg_product_rates_store_id
AFTER INSERT ON md_product_rates
FOR EACH ROW WHEN NEW.store_id IS NULL
BEGIN
    UPDATE md_product_rates SET store_id = COALESCE(
        (SELECT store_id FROM md_registration WHERE verify_flag = 1 ORDER BY store_id LIMIT 1),
        (SELECT store_id FROM md_registration ORDER BY store_id LIMIT 1)
    ) WHERE id = NEW.id;
END;
CREATE INDEX idx_td_sale_returns_date_seq ON td_sale_returns(return_date, bill_seq_no);
DELETE FROM "sqlite_sequence";
INSERT INTO "sqlite_sequence" VALUES('md_app_settings',1);
COMMIT;
