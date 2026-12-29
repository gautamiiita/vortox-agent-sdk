package com.vortox.sidecar.skill;

import com.vortox.agent.spi.ToolExecutor.ToolExecutionException;

import java.io.IOException;
import java.io.InputStream;
import java.math.BigInteger;
import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Keeps tools that take an address from the chat away from internal systems.
 *
 * <p>A tool such as {@code http_request} calls whatever URL the model passes, and the model passes
 * what the person in the chat asks for. Without this, anyone who can chat can reach whatever the
 * sidecar's network position reaches: the host's admin pages, a database console, and on AWS the
 * metadata service, which hands out the machine's credentials.
 *
 * <p>Two checks. {@link #check} looks at the address in the call, for every language, and gives a
 * clear refusal. It cannot see a redirect, or a DNS name that answers differently the second time,
 * so for Python tools {@link #protect} also loads {@code tool-guard/sitecustomize.py}, which checks
 * each connection as it is made.
 *
 * <p>Tools whose address comes from their configuration (a database host in a secret) are not
 * touched: an administrator chose that address, not the chat.
 */
final class AddressGuard {

    private static final Set<String> ADDRESS_TOKENS = Set.of(
            "url", "urls", "uri", "uris", "host", "hostname", "endpoint", "href", "link", "links");

    private final List<String> allowed;

    /** @param allowedRaw comma-separated exceptions: a host name, {@code *.suffix}, an IP or a CIDR range */
    AddressGuard(String allowedRaw) {
        this.allowed = allowedRaw == null ? List.of() : Arrays.stream(allowedRaw.split(","))
                .map(s -> stripDot(s.trim().toLowerCase(Locale.ROOT)))
                .filter(s -> !s.isEmpty())
                .toList();
    }

    /** True when the tool declares, or was given, a parameter that names an address. */
    static boolean takesAddress(SkillDefinition skill, Map<String, Object> params) {
        if (params != null && params.keySet().stream().anyMatch(AddressGuard::isAddressParam)) return true;
        return skill.inputSchema() != null
                && skill.inputSchema().get("properties") instanceof Map<?, ?> props
                && props.keySet().stream().anyMatch(k -> isAddressParam(String.valueOf(k)));
    }

    static boolean isAddressParam(String name) {
        if (name == null || name.isBlank()) return false;
        String[] tokens = name.split("[^A-Za-z0-9]+|(?<=[a-z0-9])(?=[A-Z])");
        return tokens.length > 0 && ADDRESS_TOKENS.contains(tokens[tokens.length - 1].toLowerCase(Locale.ROOT));
    }

    /** Refuses the call when an address parameter points at an internal system. */
    void check(Map<String, Object> params, boolean python) {
        if (params == null) return;
        params.forEach((name, value) -> {
            if (!isAddressParam(name)) return;
            if (value instanceof Collection<?> many) many.forEach(v -> checkAddress(v, python));
            else checkAddress(value, python);
        });
    }

    private void checkAddress(Object value, boolean python) {
        if (!(value instanceof String raw) || raw.isBlank()) return;
        String host = hostOf(raw.trim());
        if (host == null) {
            // Python tools check the connection itself; for the others an address that cannot be
            // read here could still mean something to the tool, so it is not passed on.
            if (python) return;
            throw new ToolExecutionException("'" + raw + "' is not a valid address.");
        }
        if (nameAllowed(host)) return;
        InetAddress[] found;
        try {
            found = InetAddress.getAllByName(host);
        } catch (UnknownHostException e) {
            return; // the tool reports it as it always did
        }
        for (InetAddress address : found) {
            if (isInternal(address) && !addressAllowed(address)) {
                throw new ToolExecutionException("'" + host + "' is an internal address, and tools may not call "
                        + "internal systems. An administrator can allow it with SIDECAR_TOOLS_ALLOWED_HOSTS.");
            }
        }
    }

    /** Puts the connection check in place for a Python tool; {@code dir} is this call's temp folder. */
    void protect(Map<String, String> env, Path dir) throws IOException {
        Path guardDir = Files.createDirectory(dir.resolve("guard"));
        try (InputStream in = AddressGuard.class.getResourceAsStream("/tool-guard/sitecustomize.py")) {
            if (in == null) throw new IOException("tool-guard/sitecustomize.py is missing from the sidecar");
            Files.copy(in, guardDir.resolve("sitecustomize.py"));
        }
        String existing = env.get("PYTHONPATH");
        env.put("PYTHONPATH", existing == null || existing.isBlank()
                ? guardDir.toString() : guardDir + java.io.File.pathSeparator + existing);
        env.put("VORTOX_ALLOWED_HOSTS", String.join(",", allowed));
    }

    private static String hostOf(String raw) {
        try {
            String host = new URI(raw.contains("://") ? raw : "http://" + raw).getHost();
            if (host == null || host.isBlank()) return null;
            if (host.startsWith("[")) host = host.substring(1, host.length() - 1);
            return stripDot(host.toLowerCase(Locale.ROOT));
        } catch (Exception e) {
            return null;
        }
    }

    private static String stripDot(String s) {
        return s.endsWith(".") ? s.substring(0, s.length() - 1) : s;
    }

    private boolean nameAllowed(String host) {
        return allowed.stream().anyMatch(a -> a.startsWith("*.") ? host.endsWith(a.substring(1)) : host.equals(a));
    }

    private boolean addressAllowed(InetAddress address) {
        return allowed.stream().filter(a -> a.matches("[0-9a-f.:]+(/\\d{1,3})?")).anyMatch(a -> inRange(address, a));
    }

    /** Everything that is not a public unicast address. */
    static boolean isInternal(InetAddress address) {
        if (address.isMulticastAddress() || address.isAnyLocalAddress()) return true;
        if (address.getAddress().length == 4) {
            return INTERNAL_V4.stream().anyMatch(range -> inRange(address, range));
        }
        if (inRange(address, "64:ff9b::/96")) { // an IPv4 address behind NAT64
            byte[] b = address.getAddress();
            try {
                return isInternal(InetAddress.getByAddress(Arrays.copyOfRange(b, 12, 16)));
            } catch (UnknownHostException e) {
                return true;
            }
        }
        return !inRange(address, "2000::/3") || inRange(address, "2002::/16") || inRange(address, "2001::/23")
                || inRange(address, "2001:db8::/32");
    }

    private static final List<String> INTERNAL_V4 = List.of(
            "0.0.0.0/8", "10.0.0.0/8", "100.64.0.0/10", "127.0.0.0/8", "169.254.0.0/16", "172.16.0.0/12",
            "192.0.0.0/24", "192.0.2.0/24", "192.168.0.0/16", "198.18.0.0/15", "198.51.100.0/24",
            "203.0.113.0/24", "240.0.0.0/4");

    static boolean inRange(InetAddress address, String range) {
        try {
            String[] parts = range.split("/");
            byte[] net = InetAddress.getByName(parts[0]).getAddress(); // a literal: no DNS lookup
            byte[] ip = address.getAddress();
            if (net.length != ip.length) return false;
            int bits = net.length * 8;
            int shift = bits - (parts.length > 1 ? Math.min(bits, Integer.parseInt(parts[1])) : bits);
            return new BigInteger(1, net).shiftRight(shift).equals(new BigInteger(1, ip).shiftRight(shift));
        } catch (Exception e) {
            return false;
        }
    }
}
