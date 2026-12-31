package com.cancode.gameloader

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SyntaxValidatorTest {
    @Test fun balancedBracketsPass() {
        assertTrue(SyntaxValidator.validateBrackets("int main(){ if(1){ return (2); } }", "C").first)
    }
    @Test fun unbalancedBracketsFail() {
        assertFalse(SyntaxValidator.validateBrackets("int main(){ if(1){ return 2; }", "C").first)
    }
    @Test fun luaValidPasses() {
        assertTrue(SyntaxValidator.runLiveValidation("local x = 1 + 2", "lua").first)
    }
    @Test fun luaInvalidFails() {
        assertFalse(SyntaxValidator.runLiveValidation("local = = 1", "lua").first)
    }
    @Test fun emptyBufferPasses() {
        assertTrue(SyntaxValidator.runLiveValidation("", "py").first)
    }
}
