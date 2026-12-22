"""Breaks the metrics-token guard one way at a time and checks that the tests notice. Run from the project root."""
import pathlib, subprocess
F = pathlib.Path("src/main/java/com/example/ragchat/web/AdminAccess.java")
ORIGINAL = F.read_text()
MUTATIONS = {
    "an empty metrics token is accepted": ("return !metricsToken.isEmpty()\n                && ", "return "),
    "the token opens any admin route": ("&& method.getBeanType() == MetricsController.class\n                ", ""),
    "any Authorization scheme is accepted": ('&& authorization.startsWith("Bearer ")\n                ', ""),
    "the admin token is compared instead": ("&& matches(metricsToken, authorization", "&& matches(token, authorization"),
    "any metrics token is accepted": ("&& matches(metricsToken, authorization.substring(\"Bearer \".length()));", "&& authorization.length() > 7;"),
}
try:
    for name, (old, new) in MUTATIONS.items():
        assert ORIGINAL.count(old) == 1, name
        F.write_text(ORIGINAL.replace(old, new))
        r = subprocess.run(["./mvnw", "-o", "-B", "-q", "test", "-Dtest=MetricsControllerTest,AdminAccessTest",
                            "-Dsurefire.failIfNoSpecifiedTests=false"], capture_output=True, text=True, timeout=600)
        caught = r.returncode != 0 and "Tests run:" in r.stdout and "COMPILATION ERROR" not in r.stdout
        print(f"{'caught' if caught else 'NOT CAUGHT'}: {name}", flush=True)
finally:
    F.write_text(ORIGINAL)
