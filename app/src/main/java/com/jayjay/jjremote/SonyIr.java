package com.jayjay.jjremote;

import android.content.Context;
import android.hardware.ConsumerIrManager;
import android.util.Base64;

import java.util.ArrayList;
import java.util.List;

/**
 * Sends Sony SIRC infrared codes through the phone's IR blaster (like the built-in Smart Remote).
 * The Sony IRCC base64 codes already contain the SIRC protocol, device and command,
 * so the same code table works for both Wi-Fi and IR.
 */
public class SonyIr {

    private static final int FREQ = 40000;   // Sony SIRC carrier
    private static final int T = 600;        // base unit in microseconds
    private static final int FRAME_US = 45000;

    private final ConsumerIrManager ir;

    public SonyIr(Context ctx) {
        ConsumerIrManager m = null;
        try { m = (ConsumerIrManager) ctx.getSystemService(Context.CONSUMER_IR_SERVICE); }
        catch (Exception ignored) { }
        ir = m;
    }

    public boolean available() {
        try { return ir != null && ir.hasIrEmitter(); }
        catch (Exception e) { return false; }
    }

    /** Transmit a key given its IRCC base64 code. Returns null on success, otherwise an error message. */
    public String sendIrcc(String ircc, int frames) {
        if (!available()) return "Walang IR blaster ang phone";
        try {
            byte[] b = Base64.decode(ircc, Base64.DEFAULT);
            if (b.length < 12) return "Maling code";
            int type = b[3] & 0xFF;
            int command = b[11] & 0x7F;
            int bits;
            long data;
            if (type == 1) {            // 12-bit: 7 cmd + 5 device
                int device = b[7] & 0x1F;
                bits = 12;
                data = command | ((long) device << 7);
            } else if (type == 2) {     // 15-bit: 7 cmd + 8 device
                int device = b[7] & 0xFF;
                bits = 15;
                data = command | ((long) device << 7);
            } else if (type == 3) {     // 20-bit: 7 cmd + 5 device + 8 extended
                int device = b[7] & 0x1F;
                int ext = b[6] & 0xFF;
                bits = 20;
                data = command | ((long) device << 7) | ((long) ext << 12);
            } else {
                return "Hindi suportadong IR code type " + type;
            }
            ir.transmit(FREQ, pattern(data, bits, frames));
            return null;
        } catch (Exception e) {
            return "IR error: " + e.getMessage();
        }
    }

    private static int[] pattern(long data, int bits, int frames) {
        List<Integer> p = new ArrayList<>();
        for (int f = 0; f < frames; f++) {
            int used = 0;
            p.add(4 * T); used += 4 * T;          // header mark 2.4 ms
            for (int i = 0; i < bits; i++) {
                p.add(T); used += T;              // space
                int mark = ((data >> i) & 1) == 1 ? 2 * T : T;
                p.add(mark); used += mark;
            }
            p.add(Math.max(FRAME_US - used, 10000)); // gap to next frame
        }
        int[] out = new int[p.size()];
        for (int i = 0; i < out.length; i++) out[i] = p.get(i);
        return out;
    }
}
