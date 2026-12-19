// Minimal iOS app installer built on libimobiledevice.
//
// installation_proxy expects PackagePath to be a path *inside the device's
// AFC jail*, so we first upload the IPA to PublicStaging/ over AFC and then
// issue the Upgrade command against that device path.
//
// build:
//   clang -O2 -o build/install_app scripts/install_app.c \
//     $(pkg-config --cflags --libs libimobiledevice-1.0)
// usage:
//   ./build/install_app <app.app|app.ipa> [UDID]
//   ./build/install_app --list [UDID]

#include <inttypes.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <unistd.h>

static volatile int install_done = 0;
static volatile int install_error = 0;

#include <plist/plist.h>
#include <libimobiledevice/libimobiledevice.h>
#include <libimobiledevice/lockdown.h>
#include <libimobiledevice/afc.h>
#include <libimobiledevice/installation_proxy.h>

static const char *base_name(const char *path)
{
    const char *slash = strrchr(path, '/');
    return slash ? slash + 1 : path;
}

static int is_directory(const char *path)
{
    struct stat st;
    return stat(path, &st) == 0 && S_ISDIR(st.st_mode);
}

// Read CFBundleIdentifier from a local .app bundle's Info.plist.
static int read_bundle_id(const char *app_path, char *out, size_t out_len)
{
    char plist_path[4096];
    snprintf(plist_path, sizeof(plist_path), "%s/Info.plist", app_path);

    FILE *fp = fopen(plist_path, "rb");
    if (!fp) {
        return -1;
    }
    fseek(fp, 0, SEEK_END);
    long size = ftell(fp);
    fseek(fp, 0, SEEK_SET);
    if (size <= 0) {
        fclose(fp);
        return -1;
    }
    char *buf = malloc((size_t)size);
    if (!buf || fread(buf, 1, (size_t)size, fp) != (size_t)size) {
        free(buf);
        fclose(fp);
        return -1;
    }
    fclose(fp);

    plist_t plist = NULL;
    plist_from_memory(buf, (uint32_t)size, &plist, NULL);
    free(buf);
    if (!plist) {
        return -1;
    }

    plist_t node = plist_dict_get_item(plist, "CFBundleIdentifier");
    char *value = NULL;
    if (node) {
        plist_get_string_val(node, &value);
    }
    int rc = -1;
    if (value) {
        snprintf(out, out_len, "%s", value);
        rc = 0;
        free(value);
    }
    plist_free(plist);
    return rc;
}

static void install_status_cb(plist_t command, plist_t status, void *user_data)
{
    (void)user_data;
    char *command_name = NULL;
    char *status_name = NULL;
    char *error_name = NULL;
    char *error_desc = NULL;
    uint64_t error_code = 0;

    if (command) {
        instproxy_command_get_name(command, &command_name);
    }
    if (!status) {
        free(command_name);
        return;
    }
    instproxy_status_get_name(status, &status_name);
    instproxy_status_get_error(status, &error_name, &error_desc, &error_code);

    if (error_name) {
        fprintf(stderr,
                "[install] %s failed: %s (0x%08" PRIx64 ") %s\n",
                command_name ? command_name : "?",
                error_name,
                error_code,
                error_desc ? error_desc : "");
        install_error = 1;
        install_done = 1;
    } else if (status_name) {
        printf("[install] %s: %s\n",
               command_name ? command_name : "?",
               status_name);
        if (strcmp(status_name, "Complete") == 0) {
            install_done = 1;
        }
    }
    fflush(stdout);
    fflush(stderr);

    free(command_name);
    free(status_name);
    free(error_name);
    free(error_desc);
}

// Package a .app directory into an IPA at out_path via the system zip tool.
static int make_ipa(const char *app_path, const char *out_path)
{
    char tmpdir[] = "/tmp/kmpipa.XXXXXX";
    if (!mkdtemp(tmpdir)) {
        perror("mkdtemp");
        return -1;
    }

    char cmd[4096];
    snprintf(cmd, sizeof(cmd),
             "mkdir -p '%s/Payload' && cp -R '%s' '%s/Payload/' && "
             "(cd '%s' && zip -qry '%s' Payload)",
             tmpdir, app_path, tmpdir, tmpdir, out_path);
    int rc = system(cmd);

    snprintf(cmd, sizeof(cmd), "rm -rf '%s'", tmpdir);
    if (system(cmd) != 0) { /* best effort */ }
    return rc == 0 ? 0 : -1;
}

static int upload_file(idevice_t device, const char *local_path, const char *remote_path)
{
    afc_client_t afc = NULL;
    if (afc_client_start_service(device, &afc, "kmp-installer") != AFC_E_SUCCESS) {
        fprintf(stderr, "error: cannot start AFC service\n");
        return -1;
    }

    // PublicStaging is where installation_proxy picks up packages; it usually
    // already exists, so a failure here is not fatal.
    afc_make_directory(afc, "PublicStaging");

    uint64_t handle = 0;
    if (afc_file_open(afc, remote_path, AFC_FOPEN_WRONLY, &handle) != AFC_E_SUCCESS) {
        fprintf(stderr, "error: cannot open %s on device\n", remote_path);
        afc_client_free(afc);
        return -1;
    }

    FILE *fp = fopen(local_path, "rb");
    if (!fp) {
        perror("fopen");
        afc_file_close(afc, handle);
        afc_client_free(afc);
        return -1;
    }

    static char buf[1 << 20];
    size_t n;
    long total = 0;
    while ((n = fread(buf, 1, sizeof(buf), fp)) > 0) {
        uint32_t written = 0;
        afc_error_t err = afc_file_write(afc, handle, buf, (uint32_t)n, &written);
        if (err != AFC_E_SUCCESS || written != n) {
            fprintf(stderr, "error: AFC write failed (%d, %u/%zu)\n", (int)err, written, n);
            fclose(fp);
            afc_file_close(afc, handle);
            afc_client_free(afc);
            return -1;
        }
        total += (long)n;
        printf("\r[upload] %ld bytes", total);
        fflush(stdout);
    }
    printf("\n");
    fclose(fp);
    afc_file_close(afc, handle);
    afc_client_free(afc);
    return 0;
}

int main(int argc, char **argv)
{
    if (argc < 2) {
        fprintf(stderr, "usage: %s <app.app|app.ipa|--list> [UDID]\n", argv[0]);
        return 1;
    }

    int list_mode = (strcmp(argv[1], "--list") == 0);
    const char *pkg_path = list_mode ? NULL : argv[1];
    const char *udid = (argc > 2) ? argv[2] : NULL;

    idevice_t device = NULL;
    if (idevice_new(&device, udid) != IDEVICE_E_SUCCESS) {
        fprintf(stderr, "error: no device found\n");
        return 2;
    }

    lockdownd_client_t lockdown = NULL;
    if (lockdownd_client_new_with_handshake(device, &lockdown, "kmp-installer") != LOCKDOWN_E_SUCCESS) {
        fprintf(stderr, "error: lockdownd handshake failed\n");
        idevice_free(device);
        return 3;
    }

    instproxy_client_t ipc = NULL;
    if (instproxy_client_start_service(device, &ipc, "kmp-installer") != INSTPROXY_E_SUCCESS) {
        fprintf(stderr, "error: cannot start installation_proxy service\n");
        lockdownd_client_free(lockdown);
        idevice_free(device);
        return 4;
    }

    if (list_mode) {
        plist_t apps = NULL;
        instproxy_error_t browse_result = instproxy_browse(ipc, NULL, &apps);
        if (browse_result != INSTPROXY_E_SUCCESS || !apps) {
            fprintf(stderr, "error: browse failed (%d)\n", (int)browse_result);
            instproxy_client_free(ipc);
            lockdownd_client_free(lockdown);
            idevice_free(device);
            return 5;
        }

        uint32_t count = plist_array_get_size(apps);
        printf("[list] %u apps installed\n", count);
        for (uint32_t i = 0; i < count; i++) {
            plist_t app = plist_array_get_item(apps, i);
            plist_t id_node = plist_dict_get_item(app, "CFBundleIdentifier");
            plist_t name_node = plist_dict_get_item(app, "CFBundleDisplayName");
            if (!name_node) {
                name_node = plist_dict_get_item(app, "CFBundleName");
            }
            char *app_id = NULL;
            char *app_name = NULL;
            if (id_node) plist_get_string_val(id_node, &app_id);
            if (name_node) plist_get_string_val(name_node, &app_name);
            printf("  %s  %s\n", app_id ? app_id : "(unknown)", app_name ? app_name : "");
            free(app_id);
            free(app_name);
        }
        plist_free(apps);
        instproxy_client_free(ipc);
        lockdownd_client_free(lockdown);
        idevice_free(device);
        return 0;
    }

    char ipa_path[4096];
    char bundle_id[512] = {0};
    if (is_directory(pkg_path)) {
        if (read_bundle_id(pkg_path, bundle_id, sizeof(bundle_id)) != 0) {
            fprintf(stderr, "error: cannot read CFBundleIdentifier from %s\n", pkg_path);
            instproxy_client_free(ipc);
            lockdownd_client_free(lockdown);
            idevice_free(device);
            return 6;
        }
        snprintf(ipa_path, sizeof(ipa_path), "/tmp/kmp-install-%d.ipa", getpid());
        printf("[install] packaging %s\n", pkg_path);
        if (make_ipa(pkg_path, ipa_path) != 0) {
            fprintf(stderr, "error: failed to package app bundle\n");
            instproxy_client_free(ipc);
            lockdownd_client_free(lockdown);
            idevice_free(device);
            return 6;
        }
    } else {
        snprintf(ipa_path, sizeof(ipa_path), "%s", pkg_path);
        // ideviceinstaller-style handling: only the bundle id is required to
        // name the staging path, so derive it from the archive when possible.
        char cmd[4096];
        snprintf(cmd, sizeof(cmd), "unzip -p '%s' 'Payload/*/Info.plist' > /tmp/kmp-ipa-plist-%d.bin", ipa_path, getpid());
        if (system(cmd) != 0) {
            fprintf(stderr, "error: cannot read Info.plist from %s\n", ipa_path);
        }
        char plist_path[256];
        snprintf(plist_path, sizeof(plist_path), "/tmp/kmp-ipa-plist-%d.bin", getpid());
        // reuse read_bundle_id against a fake one-file bundle layout
        char wrap_dir[] = "/tmp/kmpwrap.XXXXXX";
        if (mkdtemp(wrap_dir)) {
            char mk[4096];
            snprintf(mk, sizeof(mk), "mv '%s' '%s/Info.plist'", plist_path, wrap_dir);
            if (system(mk) != 0) { /* ignore */ }
            if (read_bundle_id(wrap_dir, bundle_id, sizeof(bundle_id)) != 0) {
                fprintf(stderr, "error: cannot determine CFBundleIdentifier\n");
            }
            char cleanup[4096];
            snprintf(cleanup, sizeof(cleanup), "rm -rf '%s'", wrap_dir);
            if (system(cleanup) != 0) { /* ignore */ }
        }
    }

    if (bundle_id[0] == '\0') {
        fprintf(stderr, "error: missing bundle identifier\n");
        instproxy_client_free(ipc);
        lockdownd_client_free(lockdown);
        idevice_free(device);
        return 6;
    }

    char remote_path[768];
    snprintf(remote_path, sizeof(remote_path), "PublicStaging/%s", bundle_id);

    printf("[install] uploading to %s\n", remote_path);
    if (upload_file(device, ipa_path, remote_path) != 0) {
        instproxy_client_free(ipc);
        lockdownd_client_free(lockdown);
        idevice_free(device);
        return 7;
    }

    plist_t client_options = plist_new_dict();
    plist_dict_set_item(client_options, "CFBundleIdentifier", plist_new_string(bundle_id));

    install_done = 0;
    install_error = 0;
    printf("[install] upgrading %s from device path %s\n", bundle_id, remote_path);
    fflush(stdout);

    instproxy_error_t result = instproxy_upgrade(ipc, remote_path, client_options, install_status_cb, NULL);
    printf("[install] instproxy_upgrade returned %d\n", (int)result);
    plist_free(client_options);

    for (int waited_ms = 0; result == INSTPROXY_E_SUCCESS && !install_done && waited_ms < 120000; waited_ms += 200) {
        usleep(200000);
    }

    instproxy_client_free(ipc);
    lockdownd_client_free(lockdown);
    idevice_free(device);

    if (result != INSTPROXY_E_SUCCESS) {
        return 8;
    }
    if (!install_done) {
        fprintf(stderr, "error: installation did not complete within timeout\n");
        return 9;
    }
    return install_error ? 10 : 0;
}
