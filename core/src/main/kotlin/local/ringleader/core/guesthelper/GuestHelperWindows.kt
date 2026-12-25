package local.ringleader.core.guesthelper

import java.util.Base64

/*
 * The PowerShell each way into a Windows system runs. The installer itself is native/ringmaster-engine/install/install.ps1.
 * Everything is staged under Program Files, where only administrators and SYSTEM can write: nobody else can prepare a file
 * there, and the bundle's hash is checked in that folder before anything is taken out of it.
 */

private const val WINDOWS_PROGRAMS = "C:\\Program Files"
/** By its full path, so no other powershell.exe on a search path can be started instead. */
internal const val WINDOWS_POWERSHELL = "C:\\Windows\\System32\\WindowsPowerShell\\v1.0\\powershell.exe"
/** Far below what Windows allows for one command line (32,767 characters). */
internal const val WINDOWS_COMMAND_LIMIT = 8_000

private const val FAILED = "RingMASTER Engine was not installed: "

/** A PowerShell string that means exactly [text]. PowerShell ends a string at a curly quote as well, so those are doubled too. */
internal fun quotePowerShell(text: String): String {
    require(text.none { it.isISOControl() }) { "A command cannot hold control characters." }
    return "'" + text.replace(Regex("['\u2018\u2019\u201A\u201B]")) { it.value + it.value } + "'"
}

private fun requireHash(sha256: String) = require(sha256.matches(Regex("[0-9a-f]{64}"))) { "The bundle hash is 64 hex digits." }

/** Checks the hash of `$w\bundle.zip`, and only then takes it apart into `$w\bundle`. */
private fun checkedExtraction(sha256: String) = listOf(
    "if((Get-FileHash -LiteralPath \"\$w\\bundle.zip\" -Algorithm SHA256).Hash -ne '$sha256')" +
        "{throw 'the bundle does not have the expected SHA-256. Nothing was installed.'}",
    "Add-Type -AssemblyName System.IO.Compression.FileSystem",
    "[IO.Compression.ZipFile]::ExtractToDirectory(\"\$w\\bundle.zip\",\"\$w\\bundle\")",
)

/** The folder inside a bundle has the bundle's own name. */
private fun installerIn(bundleName: String) = "\\bundle\\" + bundleName.removeSuffix(".zip") + "\\install.ps1"

/**
 * What the guest agent runs in a Windows guest. [root] is where the private folder is made; only tests, which must not touch
 * Program Files, give another one.
 */
internal class WindowsAgentScripts(private val root: String = WINDOWS_PROGRAMS, private val shell: String = WINDOWS_POWERSHELL) {
    fun work(run: String) = "$root\\ringmaster-engine-$run"
    fun part(work: String, index: Int) = "$work\\part-" + "%08d".format(index)

    /** Creates [work] and refuses one that exists. A Windows the Engine is not made for is said before anything is sent. */
    fun prepare(work: String): List<String> = encoded(
        "\$ErrorActionPreference='Stop'",
        "try{",
        "if(-not [Environment]::Is64BitProcess){throw 'the guest agent here is a 32-bit program. Use one of the manual ways.'}",
        "if([Environment]::OSVersion.Version.Build -lt 17763)" +
            "{throw 'it needs Windows 10 version 1809, Windows Server 2019 or later.'}",
        "New-Item -ItemType Directory -Path ${quotePowerShell(work)}|Out-Null",
        "exit 0",
        "}catch{[Console]::Error.WriteLine('$FAILED'+\$_.Exception.Message);exit 1}",
    )

    fun clean(work: String): List<String> =
        encoded("Remove-Item -LiteralPath ${quotePowerShell(work)} -Recurse -Force -ErrorAction SilentlyContinue")

    /**
     * Joins the parts, checks, installs, and says how the guest can be reached: first the addresses of the network with the
     * way out. The private folder is removed however it ends.
     */
    fun install(work: String, bundle: GuestHelperBundle, parts: Int): List<String> {
        requireHash(bundle.sha256)
        return encoded(
            "\$ErrorActionPreference='Stop'",
            "try{[Console]::OutputEncoding=New-Object Text.UTF8Encoding \$false}catch{}",
            "\$w=${quotePowerShell(work)};\$code=1",
            "try{",
            "\$z=[IO.File]::Open(\"\$w\\bundle.zip\",'CreateNew')",
            "try{for(\$i=0;\$i -lt $parts;\$i++){\$p=\"\$w\\part-\"+\$i.ToString('00000000')",
            "\$b=[IO.File]::ReadAllBytes(\$p);\$z.Write(\$b,0,\$b.Length);Remove-Item -LiteralPath \$p}}finally{\$z.Dispose()}",
            *checkedExtraction(bundle.sha256).toTypedArray(),
            "& (\$w+${quotePowerShell(installerIn(bundle.file.fileName.toString()))}) -Yes",
            "\$code=\$LASTEXITCODE",
            "if(\$code -eq 0){\$a=@();try{",
            "\$r=@(Get-NetRoute -DestinationPrefix '0.0.0.0/0','::/0' -ErrorAction SilentlyContinue|%{\$_.InterfaceIndex})",
            "\$a=@(Get-NetIPAddress -AddressState Preferred|?{\$_.IPAddress -notmatch '^(127\\.|169\\.254\\.|::1\$|fe80:)'}|" +
                "Sort-Object {\$r -notcontains \$_.InterfaceIndex}|%{(\$_.IPAddress -split '%')[0]})",
            "}catch{};'$GUEST_HELPER_ADDRESSES '+(\$a -join ' ')}",
            "}catch{[Console]::Error.WriteLine('$FAILED'+\$_.Exception.Message);\$code=1}",
            "finally{Remove-Item -LiteralPath \$w -Recurse -Force -ErrorAction SilentlyContinue}",
            "exit \$code",
        )
    }

    fun remove(): List<String> =
        listOf(shell) + OPTIONS + listOf("-File", "$root\\RingMASTER Engine\\uninstall.ps1", "-Yes")

    private fun encoded(vararg lines: String): List<String> {
        // Without the first line Windows PowerShell writes its progress as XML among the errors.
        val text = "\$ProgressPreference='SilentlyContinue'\n" + lines.joinToString("\n")
        val script = Base64.getEncoder().encodeToString(text.toByteArray(Charsets.UTF_16LE))
        val command = listOf(shell) + OPTIONS + listOf("-OutputFormat", "Text", "-EncodedCommand", script)
        check(command.sumOf { it.length + 3 } <= WINDOWS_COMMAND_LIMIT) { "The command for Windows is too long." }
        return command
    }

    private companion object {
        val OPTIONS = listOf("-NoProfile", "-NonInteractive", "-ExecutionPolicy", "Bypass")
    }
}

/**
 * One line for a PowerShell opened as Administrator: a private folder, the download, the hash, then the installer, which asks
 * before it changes anything. [curlFlags] say what the download may do; curl comes with every Windows the Engine runs on.
 */
private fun windowsFetchCommand(url: String, sha256: String, bundleName: String, curlFlags: String): String {
    requireHash(sha256)
    val lines = listOf(
        "\$ErrorActionPreference='Stop'",
        "\$ProgressPreference='SilentlyContinue'",
        "\$me=New-Object Security.Principal.WindowsPrincipal([Security.Principal.WindowsIdentity]::GetCurrent())",
        "if(-not \$me.IsInRole([Security.Principal.WindowsBuiltInRole]::Administrator))" +
            "{throw 'Open PowerShell as Administrator and paste this again.'}",
        "\$w=Join-Path \$env:ProgramFiles ('ringmaster-engine-'+[Guid]::NewGuid().ToString('N'))",
        "New-Item -ItemType Directory -Path \$w|Out-Null",
        "try{& \"\$env:SystemRoot\\System32\\curl.exe\" $curlFlags -o \"\$w\\bundle.zip\" ${quotePowerShell(url)}",
        "if(\$LASTEXITCODE -ne 0){throw 'The Engine could not be downloaded.'}",
    ) + checkedExtraction(sha256) + listOf(
        "& \"\$env:SystemRoot\\System32\\WindowsPowerShell\\v1.0\\powershell.exe\" -NoProfile -ExecutionPolicy Bypass " +
            "-File (\$w+${quotePowerShell(installerIn(bundleName))})}" +
            "finally{Remove-Item -LiteralPath \$w -Recurse -Force -ErrorAction SilentlyContinue}",
    )
    return "& {" + lines.joinToString("; ") + "}"
}

/** The one-time link on a Windows system. A redirect is not followed: the link answers itself or not at all. */
internal fun windowsLinkCommand(url: String, sha256: String, bundleName: String) = windowsFetchCommand(url, sha256, bundleName, "-q -fsS")

/** The public release on a Windows system. HTTPS only, also after a redirect. */
internal fun windowsReleaseCommand(url: String, sha256: String, bundleName: String) =
    windowsFetchCommand(url, sha256, bundleName, "-q -fsSL --proto '=https' --proto-redir '=https'")
