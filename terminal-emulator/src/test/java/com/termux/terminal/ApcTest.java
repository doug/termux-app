package com.termux.terminal;

public class ApcTest extends TerminalTestCase {

    public void testApcConsumed() {
        // Kitty graphics query should not write anything to screen, but should produce a response.
        withTerminalSized(2, 2)
            .enterString("\033_Gi=31,s=1,v=1,a=q,t=d,f=24;AAAA\033\\")
            .assertLinesAre("  ", "  ");

        String response = mOutput.getOutputAndClear();
        assertEquals("\033_Gi=31;OK\033\\", response);

        // Non-printable characters inside APC should be accumulated and consumed
        withTerminalSized(12, 2)
            .enterString("hello \033_some\023\033_\\apc#end\033\\ world")
            .assertLinesAre("hello  world", "            ");
    }

    public void testApcKittyQueryWithBel() {
        // BEL (0x07) is a valid APC terminator per the Kitty spec
        withTerminalSized(2, 2)
            .enterString("\033_Gi=42,a=q,t=d,f=24;AAAA\007")
            .assertLinesAre("  ", "  ");

        String response = mOutput.getOutputAndClear();
        assertEquals("\033_Gi=42;OK\033\\", response);
    }

    public void testNonKittyApcSilentlyConsumed() {
        // APC sequences that don't start with 'G' should be silently consumed
        withTerminalSized(5, 1)
            .enterString("ab\033_notG;data\033\\cd")
            .assertLinesAre("abcd ");
        String response = mOutput.getOutputAndClear();
        assertEquals("", response);
    }

    public void testMultipleApcSequences() {
        withTerminalSized(5, 1)
            .enterString("a\033_Gi=1,a=q\033\\b\033_Gi=2,a=q\033\\c")
            .assertLinesAre("abc  ");
        String response = mOutput.getOutputAndClear();
        assertEquals("\033_Gi=1;OK\033\\\033_Gi=2;OK\033\\", response);
    }

    public void testApcWithMaxLengthDoesNotCrash() {
        // Send a very long APC sequence - should be truncated but not crash
        withTerminalSized(5, 1);
        StringBuilder sb = new StringBuilder("\033_G");
        for (int i = 0; i < 10000; i++) sb.append('A');
        sb.append("\033\\");
        enterString(sb.toString());
        // Should not have written anything to screen
        assertLinesAre("     ");
    }
}
