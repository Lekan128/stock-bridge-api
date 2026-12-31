-- Receipt size (owner, 2026-12-31): the paper a company's receipts print on. Everyone starts on the 80 mm roll, which is
-- what every receipt printed as before. A phone or laptop with another printer keeps its own choice on the device.
ALTER TABLE clients ADD COLUMN receipt_size VARCHAR(10) NOT NULL DEFAULT 'ROLL_80'
    CONSTRAINT chk_clients_receipt_size CHECK (receipt_size IN ('ROLL_58', 'ROLL_80', 'A4'));
