package dev.hsm.manager;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.concurrent.TimeUnit;

/** Win32 helpers for the Edge app window (pin on top, resize) via a hidden PowerShell call. */
public final class WindowTools {
    public static final String WINDOW_TITLE = ManagerConfig.DEFAULT_APP_TITLE;

    private WindowTools() {
    }

    private static String prelude(String title) {
        String safe = ManagerConfig.normalizeAppTitle(title);
        String escaped = escapePsLike(safe);
        String fallback = escapePsLike(WINDOW_TITLE);
        return String.join("\n",
            "$ErrorActionPreference = 'Stop'",
            "Add-Type -Name W -Namespace N -MemberDefinition @'",
            "[DllImport(\"user32.dll\")] public static extern bool SetWindowPos(IntPtr h, IntPtr a, int x, int y, int cx, int cy, uint f);",
            "[DllImport(\"user32.dll\")] public static extern bool GetWindowRect(IntPtr h, out RECT r);",
            "[DllImport(\"user32.dll\")] public static extern bool GetClientRect(IntPtr h, out RECT r);",
            "[StructLayout(LayoutKind.Sequential)] public struct RECT { public int L, T, R, B; }",
            "'@",
            "$procs = @(Get-Process msedge -ErrorAction SilentlyContinue | Where-Object { $_.MainWindowHandle -ne 0 })",
            "$p = $procs | Where-Object { $_.MainWindowTitle -like '" + escaped + "*' } | Select-Object -First 1",
            "if (-not $p) { $p = $procs | Where-Object { $_.MainWindowTitle -like '*" + fallback + "*' } | Select-Object -First 1 }",
            "if (-not $p) { $p = $procs | Where-Object { $_.MainWindowTitle -like '*Server Manager*' } | Select-Object -First 1 }",
            "if (-not $p) { Write-Output 'NOWINDOW'; exit 3 }",
            "$h = $p.MainWindowHandle");
    }

    /** Escapes single quotes and PowerShell -like wildcard characters inside a single-quoted literal. */
    private static String escapePsLike(String s) {
        StringBuilder sb = new StringBuilder(s.length() + 8);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '\'' -> sb.append("''");
                case '`', '*', '?', '[', ']' -> sb.append('`').append(c);
                default -> sb.append(c);
            }
        }
        return sb.toString();
    }

    public static void setTopmost(String title, boolean on) {
        String body = "[void][N.W]::SetWindowPos($h, [IntPtr]" + (on ? "-1" : "-2") + ", 0, 0, 0, 0, 0x0013)";
        run(prelude(title) + "\n" + body);
    }

    /** Resizes so that the client (viewport) area becomes exactly w x h. */
    public static void resizeInner(String title, int w, int h) {
        String body = String.join("\n",
            "$wr = New-Object N.W+RECT; $cr = New-Object N.W+RECT",
            "[void][N.W]::GetWindowRect($h, [ref]$wr); [void][N.W]::GetClientRect($h, [ref]$cr)",
            "$dw = ($wr.R - $wr.L) - ($cr.R - $cr.L); $dh = ($wr.B - $wr.T) - ($cr.B - $cr.T)",
            "[void][N.W]::SetWindowPos($h, [IntPtr]::Zero, 0, 0, " + w + " + $dw, " + h + " + $dh, 0x0016)");
        run(prelude(title) + "\n" + body);
    }

    private static void run(String script) {
        try {
            String enc = Base64.getEncoder().encodeToString(script.getBytes(StandardCharsets.UTF_16LE));
            Process p = new ProcessBuilder("powershell.exe", "-NoProfile", "-NonInteractive",
                    "-WindowStyle", "Hidden", "-EncodedCommand", enc).redirectErrorStream(true).start();
            p.getOutputStream().close();
            p.getInputStream().readAllBytes();
            if (!p.waitFor(10, TimeUnit.SECONDS)) {
                p.destroyForcibly();
            }
        } catch (IOException ex) {
            throw new ApiException(500, "ウィンドウ操作に失敗: " + ex.getMessage());
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
    }
}
