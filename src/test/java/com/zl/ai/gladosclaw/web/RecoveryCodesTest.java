package com.zl.ai.gladosclaw.web;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RecoveryCodesTest {

    @Test
    void generatedCodeIsGroupedAndUnambiguous() {
        String code = RecoveryCodes.generate();
        assertEquals(19, code.length(), code);
        assertTrue(code.matches("^[A-HJ-NP-Z2-9]{4}(-[A-HJ-NP-Z2-9]{4}){3}$"), code);
        assertTrue(RecoveryCodes.isWellFormed(code), code);
        assertNotEquals(code, RecoveryCodes.generate(), "恢复码必须随机");
    }

    @Test
    void normalizeAcceptsLowercaseAndSeparators() {
        assertEquals("ABCDEFGHJKLMNPQR", RecoveryCodes.normalize("abcd-efgh jklm npqr"));
        assertEquals("ABCDEFGHJKLMNPQR", RecoveryCodes.normalize("ABCD EFGH-JKLM-NPQR"));
        assertEquals("", RecoveryCodes.normalize(null));
    }

    @Test
    void hashVerifiesOnlyTheSameCode() {
        String code = RecoveryCodes.generate();
        String hash = RecoveryCodes.hash(code);
        assertTrue(hash.startsWith("pbkdf2$"), "只保存密码哈希格式，不落明文");
        assertFalse(hash.contains(RecoveryCodes.normalize(code)), "哈希中不得出现恢复码明文");
        assertTrue(RecoveryCodes.verify(code.toLowerCase(), hash), "大小写不敏感");
        assertTrue(RecoveryCodes.verify(code.replace("-", " "), hash), "分隔符不影响校验");
        assertFalse(RecoveryCodes.verify(RecoveryCodes.generate(), hash));
        assertFalse(RecoveryCodes.verify(code, null));
        assertFalse(RecoveryCodes.verify("", hash));
    }

    @Test
    void wellFormedRejectsWrongLength() {
        assertFalse(RecoveryCodes.isWellFormed("ABCD-EFGH"));
        assertFalse(RecoveryCodes.isWellFormed(""));
        assertFalse(RecoveryCodes.isWellFormed(null));
    }
}
