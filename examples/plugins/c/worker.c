#include "sdk.h"
#include <locale.h>

/* The host uses the same JSON string encoder for mesh IDs and target IDs. */
static int same_string(const PsdJson *request, int first, int second) {
    if (first < 0 || second < 0) return 0;
    const PsdToken *a = &request->tokens[first], *b = &request->tokens[second];
    int length = a->end - a->start;
    return a->kind == '"' && b->kind == '"' && length == b->end - b->start &&
        memcmp(request->json + a->start, request->json + b->start, (size_t)length) == 0;
}

static int is_mesh_target(const PsdJson *request, int targets, int mesh_id) {
    const PsdToken *tokens = request->tokens;
    for (int target = targets + 1; target < tokens[targets].next; target = tokens[target].next) {
        int kind = psd_field(request, target, "kind");
        if (kind >= 0 && tokens[kind].end - tokens[kind].start == 6 &&
            memcmp(request->json + tokens[kind].start, "\"mesh\"", 6) == 0 &&
            same_string(request, mesh_id, psd_field(request, target, "id"))) return 1;
    }
    return 0;
}

int main(void) {
    setlocale(LC_NUMERIC, "C");
    char *line;
    while ((line = psd_read_line()) != NULL) {
        PsdToken *tokens = (PsdToken *)calloc(262144, sizeof(PsdToken));
        if (!tokens) { free(line); return 1; }
        PsdJson request = { line, 0, 0, 262144, tokens };
        if (psd_value(&request, 0) < 0) return 2;
        int id = psd_field(&request, 0, "id");
        int config = psd_field(&request, 0, "config");
        int factor = psd_field(&request, config, "factor");
        int meshes = psd_field(&request, 0, "meshes");
        int targets = psd_field(&request, 0, "targets");
        if (id < 0 || factor < 0 || meshes < 0 || targets < 0 || tokens[targets].kind != '[') return 3;
        printf("{\"protocol\":1,\"id\":"); psd_print(&request, id);
        printf(",\"commands\":[");
        int comma = 0;
        for (int mesh = meshes + 1; mesh < tokens[meshes].next; mesh = tokens[mesh].next) {
            int meshId = psd_field(&request, mesh, "id");
            int opacity = psd_field(&request, mesh, "opacity");
            if (meshId < 0 || opacity < 0) return 4;
            if (!is_mesh_target(&request, targets, meshId)) continue;
            if (comma++) putchar(',');
            printf("{\"op\":\"mesh_opacity\",\"id\":"); psd_print(&request, meshId);
            printf(",\"value\":%.9g}", psd_number(&request, opacity) * psd_number(&request, factor));
        }
        printf("]}\n"); fflush(stdout);
        free(tokens); free(line);
    }
    return 0;
}
