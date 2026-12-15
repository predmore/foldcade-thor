/* SPDX-License-Identifier: Apache-2.0 */
package app.foldcade.thor;

import java.util.Arrays;

/** EX v2: size includes the two-byte key, but excludes the size field itself. */
record ExConfig(byte[] data, int key, int offset) implements SettingFixes.Config {
    static final int ABSENT = -1;
    private static int word(byte[] data, int at) {
        return (data[at] & 255) | ((data[at + 1] & 255) << 8);
    }
    static ExConfig parse(byte[] data, int key) {
        if (data.length == 0 || data[0] != 2 || data.length > SettingFixes.LIMIT) return null;
        int found = ABSENT;
        for (int pos = 1; pos < data.length;) {
            if (data.length - pos < 4) return null;
            int size = word(data, pos);
            if (size < 2 || size > data.length - pos - 2) return null;
            if (word(data, pos + 2) == key) {
                if (found != ABSENT || size != 3 || (data[pos + 4] & 255) > 3) return null;
                found = pos;
            }
            pos += 2 + size;
        }
        return new ExConfig(data, key, found);
    }
    public int value() { return offset == ABSENT ? ABSENT : data[offset + 4]; }

    public byte[] edit(int target) {
        if (target < ABSENT || target > 3) throw new IllegalArgumentException();
        if (target == value()) return data;
        if (target == ABSENT) {
            byte[] copy = Arrays.copyOf(data, data.length - 5);
            System.arraycopy(data, offset + 5, copy, offset, copy.length - offset);
            return copy;
        }
        if (offset == ABSENT) {
            int pos = data.length;
            if (pos > SettingFixes.LIMIT - 5) return null;
            byte[] copy = Arrays.copyOf(data, pos + 5);
            copy[pos] = 3;
            copy[pos + 2] = (byte) key;
            copy[pos + 3] = (byte) (key >> 8);
            copy[pos + 4] = (byte) target;
            return copy;
        }
        byte[] copy = data.clone();
        copy[offset + 4] = (byte) target;
        return copy;
    }
}
