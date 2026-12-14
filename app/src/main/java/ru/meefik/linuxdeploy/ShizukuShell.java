package ru.meefik.linuxdeploy;

import android.content.Context;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import rikka.shizuku.Shizuku;

/**
 * Runs the linuxdeploy CLI through Shizuku.
 * <p>
 * Shizuku started from ADB runs as the "shell" user (uid 2000). That user cannot enter the
 * app's private files directory, nor chroot or mount. So in that mode the environment is
 * unpacked straight from the APK into a directory shell owns, config files are sent over
 * stdin, and the container runs with proot instead of chroot.
 * <p>
 * Shizuku started as root (uid 0) can do everything su can, so it runs the app's own
 * environment unchanged.
 */
class ShizukuShell {

    static final String SHELL_ENV_DIR = "/data/local/tmp/linuxdeploy";
    private static final String EOF = "__LINUXDEPLOY_EOF__";

    private ShizukuShell() {
    }

    /**
     * @return true if the Shizuku server runs as root
     */
    static boolean isRootMode() {
        try {
            return Shizuku.getUid() == 0;
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * Run a linuxdeploy CLI command through Shizuku
     *
     * @param c       context
     * @param cliArgs arguments for the linuxdeploy script, e.g. "-d start -m"
     * @param title   command name for the log header
     * @return true if success
     */
    static boolean cli(Context c, String cliArgs, String title) {
        List<String> params = new ArrayList<>();
        String binDir;
        if (isRootMode()) {
            // root can read the app's own environment
            binDir = PrefStore.getBinDir(c);
            params.add("cd \"" + PrefStore.getEnvDir(c) + "\" || exit 1");
        } else {
            binDir = SHELL_ENV_DIR + "/bin";
            prepareShellEnv(c, params);
        }
        params.add("printf '>>> " + title + "\\n'");
        params.add(binDir + "/linuxdeploy " + cliArgs);
        params.add("printf '<<< " + title + "\\n'");

        Process process;
        try {
            process = Shizuku.newProcess(new String[]{"sh"}, null, null);
        } catch (Throwable t) {
            Logger.log(c, "Shizuku could not start a shell: " + t.getMessage() + "\n");
            return false;
        }
        // stderr is a separate stream under Shizuku: merge it so errors reach the log
        params.add(0, "exec 2>&1");
        return EnvUtils.runScript(c, process, binDir, params);
    }

    /**
     * Add commands that sync the environment into SHELL_ENV_DIR
     */
    private static void prepareShellEnv(Context c, List<String> params) {
        final String t = SHELL_ENV_DIR;
        // re-unpack whenever the APK changes, also for rebuilds with the same version
        String installed = "0";
        try {
            installed = String.valueOf(c.getPackageManager()
                    .getPackageInfo(c.getPackageName(), 0).lastUpdateTime);
        } catch (Exception ignored) {
        }
        final String version = PrefStore.getVersion() + "-" + installed;
        final String apk = c.getApplicationInfo().sourceDir;

        StringBuilder binAssets = new StringBuilder("'assets/bin/all/*'");
        for (String dir : PrefStore.getBinAssetDirs()) {
            binAssets.append(" 'assets/bin/").append(dir).append("/*'");
        }

        params.add("umask 022");
        params.add("mkdir -p " + t + "/bin " + t + "/config " + t + "/tmp " + t + "/mnt || exit 1");
        params.add("cd " + t + " || exit 1");
        // unpack scripts and binaries from the APK when the app version changes
        params.add("if [ \"$(cat " + t + "/version 2>/dev/null)\" != \"" + version + "\" ]; then");
        params.add("  printf 'Unpacking environment to " + t + " ... '");
        params.add("  rm -rf " + t + "/.stage " + t + "/include " + t + "/bin/*");
        params.add("  mkdir " + t + "/.stage &&");
        params.add("  unzip -qo '" + apk + "' 'assets/env/*' " + binAssets + " -d " + t + "/.stage >/dev/null &&");
        params.add("  cp -R " + t + "/.stage/assets/env/. " + t + "/ &&");
        StringBuilder copyBins = new StringBuilder("  cp " + t + "/.stage/assets/bin/all/*");
        for (String dir : PrefStore.getBinAssetDirs()) {
            copyBins.append(" ").append(t).append("/.stage/assets/bin/").append(dir).append("/*");
        }
        params.add(copyBins + " " + t + "/bin/ &&");
        params.add("  chmod 755 " + t + "/bin/* &&");
        params.add("  " + t + "/bin/busybox --install -s " + t + "/bin &&");
        params.add("  echo '" + version + "' > " + t + "/version");
        params.add("  if [ $? -eq 0 ]; then echo done; else echo fail; exit 1; fi");
        params.add("  rm -rf " + t + "/.stage");
        params.add("fi");

        // linuxdeploy entry script
        writeFile(params, t + "/bin/linuxdeploy",
                "#!" + t + "/bin/sh\n" +
                        "PATH=" + t + "/bin:$PATH\n" +
                        "ENV_DIR=\"" + t + "\"\n" +
                        ". \"${ENV_DIR}/cli.sh\"\n");
        params.add("chmod 755 " + t + "/bin/linuxdeploy");

        // cli.conf
        Map<String, String> settings = PrefStore.getSettingsMap(c);
        settings.put("CHROOT_DIR", t + "/mnt");
        writeFile(params, t + "/cli.conf", toConf(settings));

        // profile: shell cannot chroot or mount, so run the container with proot
        // from a plain directory it owns
        Map<String, String> props = PrefStore.getPropertiesMap(c);
        props.put("METHOD", "proot");
        props.put("TARGET_TYPE", "directory");
        props.put("TARGET_PATH", t + "/mnt");
        props.put("CHROOT_DIR", t + "/mnt");
        writeFile(params, t + "/config/" + PrefStore.getProfileName(c) + ".conf", toConf(props));
    }

    private static String toConf(Map<String, String> map) {
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, String> e : map.entrySet()) {
            sb.append(e.getKey()).append("=\"").append(e.getValue()).append("\"\n");
        }
        return sb.toString();
    }

    private static void writeFile(List<String> params, String path, String content) {
        params.add("cat > '" + path + "' <<'" + EOF + "'\n" + content + EOF);
    }
}
