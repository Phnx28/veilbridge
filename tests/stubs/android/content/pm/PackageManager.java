package android.content.pm;

import java.util.HashSet;
import java.util.Set;

public class PackageManager {
    public static class NameNotFoundException extends Exception {}

    public final Set<String> installed = new HashSet<>();

    public ApplicationInfo getApplicationInfo(String pkg, int flags) throws NameNotFoundException {
        if (!installed.contains(pkg)) throw new NameNotFoundException();
        return new ApplicationInfo();
    }
}
