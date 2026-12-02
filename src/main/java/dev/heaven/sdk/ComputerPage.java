package dev.heaven.sdk;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * A list of Computers.
 *
 * @param computers the Computers on this page, by name
 * @param total how many match the filter
 * @param next the {@code after} of the next page, or null on the last
 * @param raw the decoded {@code data} as sent
 */
public record ComputerPage(List<Computer> computers, long total, String next, Map<String, Object> raw) {

    static ComputerPage fromJson(Map<String, Object> m) {
        List<Computer> cs = new ArrayList<>();
        for (Object o : Fields.list(m, "computers")) cs.add(Computer.fromJson(Fields.map(o)));
        String next = Fields.str(m, "next");
        return new ComputerPage(List.copyOf(cs), Fields.number(m, "total", 0), next == null || next.isEmpty() ? null : next, Fields.frozen(m));
    }

    @Override
    public String toString() {
        return "ComputerPage{computers=" + computers + ", total=" + total + ", next=" + next + "}";
    }
}
