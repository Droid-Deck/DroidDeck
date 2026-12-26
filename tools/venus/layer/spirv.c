/*
 * Clip and cull distances out of SPIR-V, for a GPU without either.
 *
 * Stripping: every ClipDistance or CullDistance variable becomes a Private one, so the shader still
 * writes and reads it but the rasterizer never sees it. Members of a gl_PerVertex block stay
 * declared (as glslang declares them unused anyway) and their accesses move to a Private stand-in.
 * Emulating: the last stage before rasterization writes its clip distances to a free varying
 * location instead, and the fragment shader reads them there and discards when one is negative.
 */
#include "mali_compat.h"

#include <spirv/unified1/spirv.h>
#include <stdlib.h>
#include <string.h>

#define OPCODE(word) ((word) & 0xffffu)
#define LENGTH(word) ((word) >> 16)
#define VERSION_1_3 0x00010300u
#define VERSION_1_4 0x00010400u

struct words {
    uint32_t *data;
    size_t count;
    size_t capacity;
    bool failed;
};

static void push(struct words *words, uint32_t word)
{
    if (words->failed)
        return;
    if (words->count == words->capacity) {
        size_t next = words->capacity ? words->capacity * 2 : 64;
        if (next < words->capacity || next > SIZE_MAX / sizeof(uint32_t)) {
            words->failed = true;
            return;
        }
        uint32_t *grown = realloc(words->data, next * sizeof(uint32_t));
        if (!grown) {
            words->failed = true;
            return;
        }
        words->data = grown;
        words->capacity = next;
    }
    words->data[words->count++] = word;
}

static void emit(struct words *words, SpvOp op, size_t count, const uint32_t *operands)
{
    push(words, (uint32_t)(count + 1) << 16 | op);
    for (size_t i = 0; i < count; i++)
        push(words, operands[i]);
}

#define EMIT(words, op, ...) \
    do { \
        const uint32_t operands_[] = {__VA_ARGS__}; \
        emit(words, op, sizeof(operands_) / sizeof(operands_[0]), operands_); \
    } while (0)

enum place { BEFORE, INSTEAD, AFTER };

struct edit {
    size_t offset;
    enum place place;
    struct words words;
};

struct new_type {
    SpvOp op;
    uint32_t operands[3];
    uint32_t count;
    uint32_t id;
};

struct module {
    uint32_t *w;
    size_t count;
    uint32_t version;
    uint32_t original_bound;
    uint32_t bound;
    size_t *def;
    size_t first_declaration;
    size_t first_function;
    struct edit *edits;
    size_t edit_count;
    struct new_type *new_types;
    size_t new_type_count;
    struct words globals;
    uint8_t *private_ids;
    uint32_t *interface_add;
    size_t interface_add_count;
    uint8_t *interface_remove;
    bool failed;
};

static bool declares_result_first(uint32_t op)
{
    return (op >= SpvOpTypeVoid && op <= SpvOpTypePipe) || op == SpvOpLabel || op == SpvOpExtInstImport ||
           op == SpvOpString;
}

static bool declares_result_second(uint32_t op)
{
    switch (op) {
    case SpvOpConstantTrue:
    case SpvOpConstantFalse:
    case SpvOpConstant:
    case SpvOpConstantComposite:
    case SpvOpConstantNull:
    case SpvOpSpecConstantTrue:
    case SpvOpSpecConstantFalse:
    case SpvOpSpecConstant:
    case SpvOpSpecConstantComposite:
    case SpvOpSpecConstantOp:
    case SpvOpUndef:
    case SpvOpVariable:
    case SpvOpFunction:
    case SpvOpFunctionParameter:
        return true;
    default:
        return false;
    }
}

static bool is_declaration(uint32_t op)
{
    return (op >= SpvOpTypeVoid && op <= SpvOpTypeForwardPointer) || declares_result_second(op);
}

static void unload(struct module *m)
{
    free(m->w);
    free(m->def);
    for (size_t i = 0; i < m->edit_count; i++)
        free(m->edits[i].words.data);
    free(m->edits);
    free(m->new_types);
    free(m->globals.data);
    free(m->private_ids);
    free(m->interface_add);
    free(m->interface_remove);
}

static bool load(struct module *m, const uint32_t *words, size_t count)
{
    memset(m, 0, sizeof(*m));
    if (count < 5 || count > SIZE_MAX / sizeof(uint32_t) || words[0] != SpvMagicNumber || words[3] == 0 ||
        words[3] > (1u << 22))
        return false;
    m->count = count;
    m->version = words[1];
    m->original_bound = m->bound = words[3];
    m->w = malloc(count * sizeof(uint32_t));
    m->def = calloc(m->bound, sizeof(size_t));
    /* Room for every id the rewrite can add. */
    m->private_ids = calloc(m->bound + 4096, 1);
    m->interface_remove = calloc(m->bound, 1);
    if (!m->w || !m->def || !m->private_ids || !m->interface_remove) {
        unload(m);
        return false;
    }
    memcpy(m->w, words, count * sizeof(uint32_t));
    for (size_t i = 5; i < count;) {
        uint32_t length = LENGTH(m->w[i]);
        uint32_t op = OPCODE(m->w[i]);
        if (length == 0 || i + length > count) {
            unload(m);
            return false;
        }
        uint32_t result = 0;
        if (declares_result_first(op) && length > 1)
            result = m->w[i + 1];
        else if (declares_result_second(op) && length > 2)
            result = m->w[i + 2];
        if (result && result < m->bound)
            m->def[result] = i;
        if (!m->first_declaration && is_declaration(op))
            m->first_declaration = i;
        if (!m->first_function && op == SpvOpFunction)
            m->first_function = i;
        i += length;
    }
    if (!m->first_declaration || !m->first_function) {
        unload(m);
        return false;
    }
    return true;
}

static struct words *edit(struct module *m, size_t offset, enum place place)
{
    if (m->edit_count == SIZE_MAX / sizeof(*m->edits)) {
        m->failed = true;
        return &m->globals;
    }
    struct edit *grown = realloc(m->edits, (m->edit_count + 1) * sizeof(*m->edits));
    if (!grown) {
        m->failed = true;
        return &m->globals;
    }
    m->edits = grown;
    struct edit *e = &m->edits[m->edit_count++];
    *e = (struct edit){.offset = offset, .place = place};
    return &e->words;
}

static uint32_t new_id(struct module *m)
{
    return m->bound++;
}

static bool is_private(const struct module *m, uint32_t id)
{
    return id < m->original_bound + 4096 && m->private_ids[id];
}

static void mark_private(struct module *m, uint32_t id)
{
    if (id < m->original_bound + 4096)
        m->private_ids[id] = 1;
    else
        m->failed = true;
}

/* The defining instruction of an id from the original module, or 0. */
static size_t definition(const struct module *m, uint32_t id)
{
    return id < m->original_bound ? m->def[id] : 0;
}

static uint32_t find_type(struct module *m, SpvOp op, const uint32_t *operands, uint32_t count)
{
    for (size_t i = 5; i < m->first_function; i += LENGTH(m->w[i])) {
        if (OPCODE(m->w[i]) == op && LENGTH(m->w[i]) == count + 2 &&
            !memcmp(&m->w[i + 2], operands, count * sizeof(uint32_t)))
            return m->w[i + 1];
    }
    for (size_t i = 0; i < m->new_type_count; i++) {
        struct new_type *t = &m->new_types[i];
        if (t->op == op && t->count == count && !memcmp(t->operands, operands, count * sizeof(uint32_t)))
            return t->id;
    }
    return 0;
}

static uint32_t add_type(struct module *m, struct words *where, SpvOp op, const uint32_t *operands, uint32_t count)
{
    uint32_t id = new_id(m);
    push(where, (count + 2) << 16 | op);
    push(where, id);
    for (uint32_t i = 0; i < count; i++)
        push(where, operands[i]);
    if (m->new_type_count == SIZE_MAX / sizeof(*m->new_types)) {
        m->failed = true;
        return id;
    }
    struct new_type *grown = realloc(m->new_types, (m->new_type_count + 1) * sizeof(*m->new_types));
    if (!grown) {
        m->failed = true;
        return id;
    }
    m->new_types = grown;
    struct new_type *t = &m->new_types[m->new_type_count++];
    *t = (struct new_type){.op = op, .count = count, .id = id};
    memcpy(t->operands, operands, count * sizeof(uint32_t));
    return id;
}

/* Right after its pointee, so a global variable declared before the end of the types can use it. */
static uint32_t pointer_type(struct module *m, uint32_t storage, uint32_t pointee)
{
    uint32_t operands[2] = {storage, pointee};
    uint32_t id = find_type(m, SpvOpTypePointer, operands, 2);
    if (id)
        return id;
    size_t pointee_def = definition(m, pointee);
    struct words *where = pointee_def ? edit(m, pointee_def, AFTER) : &m->globals;
    return add_type(m, where, SpvOpTypePointer, operands, 2);
}

static uint32_t scalar_type(struct module *m, SpvOp op, const uint32_t *operands, uint32_t count)
{
    uint32_t id = find_type(m, op, operands, count);
    return id ? id : add_type(m, &m->globals, op, operands, count);
}

static uint32_t float_type(struct module *m)
{
    const uint32_t width = 32;
    return scalar_type(m, SpvOpTypeFloat, &width, 1);
}

static uint32_t uint_type(struct module *m)
{
    const uint32_t operands[2] = {32, 0};
    return scalar_type(m, SpvOpTypeInt, operands, 2);
}

static uint32_t bool_type(struct module *m)
{
    return scalar_type(m, SpvOpTypeBool, NULL, 0);
}

static uint32_t constant(struct module *m, uint32_t type, uint32_t value)
{
    for (size_t i = 5; i < m->first_function; i += LENGTH(m->w[i])) {
        if (OPCODE(m->w[i]) == SpvOpConstant && LENGTH(m->w[i]) == 4 && m->w[i + 1] == type && m->w[i + 3] == value)
            return m->w[i + 2];
    }
    uint32_t id = new_id(m);
    EMIT(&m->globals, SpvOpConstant, type, id, value);
    return id;
}

static bool constant_value(const struct module *m, uint32_t id, uint32_t *value)
{
    size_t d = definition(m, id);
    if (!d || OPCODE(m->w[d]) != SpvOpConstant || LENGTH(m->w[d]) != 4)
        return false;
    *value = m->w[d + 3];
    return true;
}

/* What a pointer type points to, and where. */
static bool pointer_parts(const struct module *m, uint32_t pointer, uint32_t *storage, uint32_t *pointee)
{
    size_t d = definition(m, pointer);
    if (!d || OPCODE(m->w[d]) != SpvOpTypePointer)
        return false;
    *storage = m->w[d + 2];
    *pointee = m->w[d + 3];
    return true;
}

static bool is_float32(const struct module *m, uint32_t type)
{
    size_t d = definition(m, type);
    return d && OPCODE(m->w[d]) == SpvOpTypeFloat && m->w[d + 2] == 32;
}

/* Varying locations a type takes up. */
static uint32_t location_span(const struct module *m, uint32_t type, int depth)
{
    size_t d = definition(m, type);
    if (!d || depth > 8)
        return 1;
    uint32_t value;
    switch (OPCODE(m->w[d])) {
    case SpvOpTypeArray:
        return constant_value(m, m->w[d + 3], &value) ? value * location_span(m, m->w[d + 2], depth + 1) : 1;
    case SpvOpTypeMatrix:
        return m->w[d + 3] * location_span(m, m->w[d + 2], depth + 1);
    case SpvOpTypeStruct: {
        uint32_t span = 0;
        for (uint32_t i = 2; i < LENGTH(m->w[d]); i++)
            span += location_span(m, m->w[d + i], depth + 1);
        return span;
    }
    case SpvOpTypeVector: {
        size_t component = definition(m, m->w[d + 2]);
        bool wide = component && m->w[component + 2] == 64;
        return wide && m->w[d + 3] > 2 ? 2 : 1;
    }
    default:
        return 1;
    }
}

struct distance_var {
    uint32_t id;
    uint32_t built_in;
    uint32_t storage;
    size_t decoration;
};

struct distance_member {
    uint32_t structure;
    uint32_t member;
};

struct analysis {
    struct distance_var vars[8];
    uint32_t var_count;
    struct distance_member members[8];
    uint32_t member_count;
    bool member_locations;
};

static bool is_distance(uint32_t built_in)
{
    return built_in == SpvBuiltInClipDistance || built_in == SpvBuiltInCullDistance;
}

static void analyze(struct module *m, struct analysis *a)
{
    memset(a, 0, sizeof(*a));
    for (size_t i = 5; i < m->first_declaration; i += LENGTH(m->w[i])) {
        uint32_t op = OPCODE(m->w[i]);
        if (op == SpvOpDecorate && LENGTH(m->w[i]) == 4 && m->w[i + 2] == SpvDecorationBuiltIn &&
            is_distance(m->w[i + 3])) {
            uint32_t storage, pointee;
            size_t d = definition(m, m->w[i + 1]);
            if (a->var_count < 8 && d && OPCODE(m->w[d]) == SpvOpVariable &&
                pointer_parts(m, m->w[d + 1], &storage, &pointee)) {
                a->vars[a->var_count++] =
                    (struct distance_var){.id = m->w[i + 1], .built_in = m->w[i + 3], .storage = storage, .decoration = i};
            } else {
                m->failed = true;
            }
        } else if (op == SpvOpMemberDecorate && LENGTH(m->w[i]) == 5 && m->w[i + 3] == SpvDecorationBuiltIn &&
                   is_distance(m->w[i + 4])) {
            if (a->member_count < 8)
                a->members[a->member_count++] = (struct distance_member){m->w[i + 1], m->w[i + 2]};
            else
                m->failed = true;
        } else if (op == SpvOpMemberDecorate && LENGTH(m->w[i]) >= 5 && m->w[i + 3] == SpvDecorationLocation) {
            a->member_locations = true;
        }
    }
}

static bool uses_distances(const uint32_t *words, size_t count)
{
    for (size_t i = 5; i + 1 < count && LENGTH(words[i]); i += LENGTH(words[i])) {
        uint32_t op = OPCODE(words[i]);
        if (op == SpvOpCapability && (words[i + 1] == SpvCapabilityClipDistance || words[i + 1] == SpvCapabilityCullDistance))
            return true;
        if (op != SpvOpCapability && op != SpvOpExtension && op != SpvOpExtInstImport && op != SpvOpMemoryModel)
            break;
    }
    return false;
}

bool spirv_uses_distances(const uint32_t *words, size_t count)
{
    return count > 5 && words[0] == SpvMagicNumber && uses_distances(words, count);
}

static void remove_capabilities(struct module *m)
{
    for (size_t i = 5; i < m->first_declaration; i += LENGTH(m->w[i])) {
        if (OPCODE(m->w[i]) == SpvOpCapability &&
            (m->w[i + 1] == SpvCapabilityClipDistance || m->w[i + 1] == SpvCapabilityCullDistance))
            edit(m, i, INSTEAD);
    }
}

static void add_to_interface(struct module *m, uint32_t id)
{
    if (m->interface_add_count == SIZE_MAX / sizeof(uint32_t)) {
        m->failed = true;
        return;
    }
    uint32_t *grown = realloc(m->interface_add, (m->interface_add_count + 1) * sizeof(uint32_t));
    if (!grown) {
        m->failed = true;
        return;
    }
    m->interface_add = grown;
    m->interface_add[m->interface_add_count++] = id;
}

/* A standalone distance variable becomes Private, and its decorations go. */
static void privatize(struct module *m, uint32_t id)
{
    size_t d = definition(m, id);
    uint32_t storage, pointee;
    pointer_parts(m, m->w[d + 1], &storage, &pointee);
    m->w[d + 1] = pointer_type(m, SpvStorageClassPrivate, pointee);
    m->w[d + 3] = SpvStorageClassPrivate;
    mark_private(m, id);
    /* Before SPIR-V 1.4 an entry point lists only its inputs and outputs. */
    if (m->version < VERSION_1_4)
        m->interface_remove[id] = 1;
    for (size_t i = 5; i < m->first_declaration; i += LENGTH(m->w[i])) {
        if (OPCODE(m->w[i]) == SpvOpDecorate && m->w[i + 1] == id)
            edit(m, i, INSTEAD);
    }
}

struct block_var {
    uint32_t id;
    uint32_t structure;
    bool arrayed;
    uint32_t array_length;
};

struct stand_in {
    uint32_t block;
    uint32_t member;
    uint32_t variable;
};

/* Every variable of a block type with a distance member, and a Private stand-in per member. */
static uint32_t make_stand_ins(struct module *m, const struct analysis *a, struct stand_in *stand_ins, uint32_t max)
{
    uint32_t count = 0;
    for (size_t i = m->first_declaration; i < m->first_function; i += LENGTH(m->w[i])) {
        if (OPCODE(m->w[i]) != SpvOpVariable)
            continue;
        uint32_t storage, pointee;
        if (!pointer_parts(m, m->w[i + 1], &storage, &pointee))
            continue;
        struct block_var var = {.id = m->w[i + 2], .structure = pointee};
        size_t d = definition(m, pointee);
        if (d && OPCODE(m->w[d]) == SpvOpTypeArray) {
            var.arrayed = true;
            var.structure = m->w[d + 2];
            var.array_length = m->w[d + 3];
        }
        for (uint32_t k = 0; k < a->member_count; k++) {
            if (a->members[k].structure != var.structure)
                continue;
            if (count == max) {
                m->failed = true;
                return count;
            }
            size_t s = definition(m, var.structure);
            uint32_t member_type = m->w[s + 2 + a->members[k].member];
            uint32_t type = member_type;
            if (var.arrayed) {
                const uint32_t operands[2] = {member_type, var.array_length};
                type = add_type(m, &m->globals, SpvOpTypeArray, operands, 2);
            }
            uint32_t variable = new_id(m);
            EMIT(&m->globals, SpvOpVariable, pointer_type(m, SpvStorageClassPrivate, type), variable,
                 SpvStorageClassPrivate);
            if (m->version >= VERSION_1_4)
                add_to_interface(m, variable);
            stand_ins[count++] = (struct stand_in){var.id, a->members[k].member, variable};
        }
    }
    return count;
}

static const struct stand_in *find_stand_in(const struct module *m, const struct stand_in *stand_ins, uint32_t count,
                                            uint32_t base, uint32_t member_index)
{
    uint32_t member;
    if (!constant_value(m, member_index, &member))
        return NULL;
    for (uint32_t i = 0; i < count; i++) {
        if (stand_ins[i].block == base && stand_ins[i].member == member)
            return &stand_ins[i];
    }
    return NULL;
}

static bool is_arrayed_block(const struct module *m, uint32_t variable)
{
    size_t d = definition(m, variable);
    uint32_t storage, pointee;
    if (!d || !pointer_parts(m, m->w[d + 1], &storage, &pointee))
        return false;
    size_t p = definition(m, pointee);
    return p && OPCODE(m->w[p]) == SpvOpTypeArray;
}

/*
 * One pass over the function bodies: accesses to a distance member go to its stand-in, and every
 * pointer derived from a Private one becomes Private too. A Private pointer handed to a function
 * or merged through a phi would need its types changed beyond this, so that fails the rewrite.
 */
static void retarget_accesses(struct module *m, const struct stand_in *stand_ins, uint32_t stand_in_count)
{
    for (size_t i = m->first_function; i < m->count; i += LENGTH(m->w[i])) {
        uint32_t op = OPCODE(m->w[i]);
        uint32_t length = LENGTH(m->w[i]);
        switch (op) {
        case SpvOpAccessChain:
        case SpvOpInBoundsAccessChain: {
            uint32_t base = m->w[i + 3];
            bool arrayed = is_arrayed_block(m, base);
            uint32_t member_position = arrayed ? 5 : 4;
            const struct stand_in *stand_in =
                length > member_position
                    ? find_stand_in(m, stand_ins, stand_in_count, base, m->w[i + member_position])
                    : NULL;
            uint32_t storage, pointee;
            if (stand_in) {
                if (!pointer_parts(m, m->w[i + 1], &storage, &pointee)) {
                    m->failed = true;
                    break;
                }
                /* Before edit(): a new pointer type is an edit too, and would move the chain's buffer. */
                uint32_t type = pointer_type(m, SpvStorageClassPrivate, pointee);
                struct words *chain = edit(m, i, INSTEAD);
                push(chain, (length - 1) << 16 | op);
                push(chain, type);
                push(chain, m->w[i + 2]);
                push(chain, stand_in->variable);
                for (uint32_t k = 4; k < length; k++) {
                    if (k != member_position)
                        push(chain, m->w[i + k]);
                }
                mark_private(m, m->w[i + 2]);
            } else if (is_private(m, base)) {
                if (!pointer_parts(m, m->w[i + 1], &storage, &pointee)) {
                    m->failed = true;
                    break;
                }
                m->w[i + 1] = pointer_type(m, SpvStorageClassPrivate, pointee);
                mark_private(m, m->w[i + 2]);
            }
            break;
        }
        case SpvOpPtrAccessChain:
        case SpvOpCopyObject:
            if (is_private(m, m->w[i + 3])) {
                uint32_t storage, pointee;
                if (!pointer_parts(m, m->w[i + 1], &storage, &pointee)) {
                    m->failed = true;
                    break;
                }
                m->w[i + 1] = pointer_type(m, SpvStorageClassPrivate, pointee);
                mark_private(m, m->w[i + 2]);
            }
            break;
        case SpvOpFunctionCall:
            for (uint32_t k = 4; k < length; k++) {
                if (is_private(m, m->w[i + k]))
                    m->failed = true;
            }
            break;
        case SpvOpPhi:
        case SpvOpSelect:
            for (uint32_t k = 3; k < length; k++) {
                if (is_private(m, m->w[i + k]))
                    m->failed = true;
            }
            break;
        default:
            break;
        }
    }
}

static uint32_t string_words(const uint32_t *words, uint32_t available)
{
    for (uint32_t i = 0; i < available; i++) {
        uint32_t word = words[i];
        if (!(word & 0xff) || !(word & 0xff00) || !(word & 0xff0000) || !(word & 0xff000000))
            return i + 1;
    }
    return available;
}

static void rewrite_interfaces(struct module *m)
{
    for (size_t i = 5; i < m->first_declaration; i += LENGTH(m->w[i])) {
        if (OPCODE(m->w[i]) != SpvOpEntryPoint)
            continue;
        uint32_t length = LENGTH(m->w[i]);
        uint32_t first = 3 + string_words(&m->w[i + 3], length - 3);
        struct words *entry = edit(m, i, INSTEAD);
        push(entry, 0);
        for (uint32_t k = 1; k < first; k++)
            push(entry, m->w[i + k]);
        for (uint32_t k = first; k < length; k++) {
            uint32_t id = m->w[i + k];
            if (id >= m->original_bound || !m->interface_remove[id])
                push(entry, id);
        }
        for (size_t k = 0; k < m->interface_add_count; k++)
            push(entry, m->interface_add[k]);
        if (!entry->failed && entry->count)
            entry->data[0] = (uint32_t)entry->count << 16 | SpvOpEntryPoint;
    }
}

static void emit_edits(const struct module *m, struct words *out, size_t offset, enum place place, bool *replaced)
{
    for (size_t k = 0; k < m->edit_count; k++) {
        const struct edit *e = &m->edits[k];
        if (e->offset != offset || e->place != place)
            continue;
        for (size_t j = 0; j < e->words.count; j++)
            push(out, e->words.data[j]);
        if (replaced)
            *replaced = true;
    }
}

static bool finish(struct module *m, struct spirv_code *out)
{
    if (m->failed || m->globals.failed)
        return false;
    rewrite_interfaces(m);
    if (m->failed || m->globals.failed)
        return false;
    for (size_t k = 0; k < m->edit_count; k++) {
        if (m->edits[k].words.failed)
            return false;
    }
    struct words result = {0};
    for (int i = 0; i < 5; i++)
        push(&result, m->w[i]);
    if (result.failed) {
        free(result.data);
        return false;
    }
    result.data[3] = m->bound;
    for (size_t i = 5; i < m->count; i += LENGTH(m->w[i])) {
        if (i == m->first_function) {
            for (size_t j = 0; j < m->globals.count; j++)
                push(&result, m->globals.data[j]);
        }
        emit_edits(m, &result, i, BEFORE, NULL);
        bool replaced = false;
        emit_edits(m, &result, i, INSTEAD, &replaced);
        if (!replaced) {
            for (uint32_t j = 0; j < LENGTH(m->w[i]); j++)
                push(&result, m->w[i + j]);
        }
        emit_edits(m, &result, i, AFTER, NULL);
    }
    if (result.failed) {
        free(result.data);
        return false;
    }
    out->words = result.data;
    out->count = result.count;
    return true;
}

static void strip(struct module *m, const struct analysis *a, uint32_t keep)
{
    for (uint32_t i = 0; i < a->var_count; i++) {
        if (a->vars[i].id != keep)
            privatize(m, a->vars[i].id);
    }
    struct stand_in stand_ins[16];
    uint32_t count = make_stand_ins(m, a, stand_ins, 16);
    retarget_accesses(m, stand_ins, count);
    remove_capabilities(m);
}

bool spirv_strip_distances(const uint32_t *words, size_t count, struct spirv_code *out)
{
    struct module m;
    if (!load(&m, words, count))
        return false;
    struct analysis a;
    analyze(&m, &a);
    strip(&m, &a, 0);
    bool done = finish(&m, out);
    unload(&m);
    return done;
}

static bool is_second_source(const uint32_t *w)
{
    return OPCODE(w[0]) == SpvOpDecorate && LENGTH(w[0]) == 4 && w[2] == SpvDecorationIndex && w[3] == 1;
}

bool spirv_uses_dual_source(const uint32_t *words, size_t count)
{
    if (count <= 5 || words[0] != SpvMagicNumber)
        return false;
    for (size_t i = 5; i < count && LENGTH(words[i]) && i + LENGTH(words[i]) <= count; i += LENGTH(words[i])) {
        if (is_declaration(OPCODE(words[i])))
            break;
        if (is_second_source(&words[i]))
            return true;
    }
    return false;
}

bool spirv_strip_dual_source(const uint32_t *words, size_t count, struct spirv_code *out)
{
    struct module m;
    if (!load(&m, words, count))
        return false;
    uint32_t outputs[8];
    uint32_t output_count = 0;
    for (size_t i = 5; i < m.first_declaration; i += LENGTH(m.w[i])) {
        if (!is_second_source(&m.w[i]))
            continue;
        size_t d = definition(&m, m.w[i + 1]);
        uint32_t storage, pointee;
        if (output_count == 8 || !d || OPCODE(m.w[d]) != SpvOpVariable ||
            !pointer_parts(&m, m.w[d + 1], &storage, &pointee) || storage != SpvStorageClassOutput)
            m.failed = true;
        else
            outputs[output_count++] = m.w[i + 1];
    }
    for (uint32_t i = 0; i < output_count && !m.failed; i++)
        privatize(&m, outputs[i]);
    retarget_accesses(&m, NULL, 0);
    bool done = finish(&m, out);
    unload(&m);
    return done;
}

static const struct distance_var *clip_output(const struct module *m, const struct analysis *a, uint32_t *length)
{
    for (uint32_t i = 0; i < a->var_count; i++) {
        const struct distance_var *var = &a->vars[i];
        if (var->built_in != SpvBuiltInClipDistance || var->storage != SpvStorageClassOutput)
            continue;
        uint32_t storage, pointee;
        pointer_parts(m, m->w[definition(m, var->id) + 1], &storage, &pointee);
        size_t d = definition(m, pointee);
        if (d && OPCODE(m->w[d]) == SpvOpTypeArray && is_float32(m, m->w[d + 2]) &&
            constant_value(m, m->w[d + 3], length))
            return var;
    }
    return NULL;
}

void spirv_clip_info(const uint32_t *words, size_t count, enum clip_role role, struct clip_info *info)
{
    memset(info, 0, sizeof(*info));
    struct module m;
    if (!load(&m, words, count)) {
        info->locations_used = UINT32_MAX;
        return;
    }
    struct analysis a;
    analyze(&m, &a);
    if (role == CLIP_PRODUCER)
        info->has_clip = clip_output(&m, &a, &info->clip_count) != NULL;
    uint32_t storage_wanted = role == CLIP_PRODUCER ? SpvStorageClassOutput : SpvStorageClassInput;
    for (size_t i = 5; i < m.first_declaration; i += LENGTH(m.w[i])) {
        if (OPCODE(m.w[i]) != SpvOpDecorate || LENGTH(m.w[i]) != 4 || m.w[i + 2] != SpvDecorationLocation)
            continue;
        size_t d = definition(&m, m.w[i + 1]);
        uint32_t storage, pointee;
        if (!d || OPCODE(m.w[d]) != SpvOpVariable || !pointer_parts(&m, m.w[d + 1], &storage, &pointee) ||
            storage != storage_wanted)
            continue;
        uint32_t end = m.w[i + 3] + location_span(&m, pointee, 0);
        if (end > info->locations_used)
            info->locations_used = end;
    }
    if (a.member_locations || m.failed)
        info->locations_used = UINT32_MAX;
    unload(&m);
}

/* Fragment shader: read the clip distances at `location` and discard when any is negative. */
static void add_clip_test(struct module *m, uint32_t location, uint32_t clip_count)
{
    uint32_t float_id = float_type(m);
    uint32_t uint_id = uint_type(m);
    uint32_t bool_id = bool_type(m);
    const uint32_t array_operands[2] = {float_id, constant(m, uint_id, clip_count)};
    uint32_t array_id = add_type(m, &m->globals, SpvOpTypeArray, array_operands, 2);
    uint32_t input_pointer = pointer_type(m, SpvStorageClassInput, array_id);
    uint32_t element_pointer = pointer_type(m, SpvStorageClassInput, float_id);
    uint32_t zero = constant(m, float_id, 0);
    uint32_t indices[8];
    for (uint32_t i = 0; i < clip_count; i++)
        indices[i] = constant(m, uint_id, i);
    uint32_t input = new_id(m);
    EMIT(&m->globals, SpvOpVariable, input_pointer, input, SpvStorageClassInput);
    EMIT(edit(m, m->first_declaration, BEFORE), SpvOpDecorate, input, SpvDecorationLocation, location);
    add_to_interface(m, input);

    for (size_t i = 5; i < m->first_declaration; i += LENGTH(m->w[i])) {
        if (OPCODE(m->w[i]) != SpvOpEntryPoint || m->w[i + 1] != SpvExecutionModelFragment)
            continue;
        size_t function = definition(m, m->w[i + 2]);
        if (!function) {
            m->failed = true;
            return;
        }
        size_t label = function + LENGTH(m->w[function]);
        if (label >= m->count || OPCODE(m->w[label]) != SpvOpLabel) {
            m->failed = true;
            return;
        }
        /* Function variables must open the entry block, so the test goes after them. */
        size_t last = label;
        for (size_t k = label + LENGTH(m->w[label]); k < m->count; k += LENGTH(m->w[k])) {
            uint32_t op = OPCODE(m->w[k]);
            if (op != SpvOpVariable && op != SpvOpLine && op != SpvOpNoLine)
                break;
            last = k;
        }
        uint32_t original_label = m->w[label + 1];
        uint32_t entry = new_id(m), kill = new_id(m), join = new_id(m);
        EMIT(edit(m, label, INSTEAD), SpvOpLabel, entry);
        struct words *test = edit(m, last, AFTER);
        uint32_t any = 0;
        for (uint32_t c = 0; c < clip_count; c++) {
            uint32_t pointer = new_id(m), value = new_id(m), negative = new_id(m);
            EMIT(test, SpvOpAccessChain, element_pointer, pointer, input, indices[c]);
            EMIT(test, SpvOpLoad, float_id, value, pointer);
            EMIT(test, SpvOpFOrdLessThan, bool_id, negative, value, zero);
            if (any) {
                uint32_t either = new_id(m);
                EMIT(test, SpvOpLogicalOr, bool_id, either, any, negative);
                any = either;
            } else {
                any = negative;
            }
        }
        EMIT(test, SpvOpSelectionMerge, join, SpvSelectionControlMaskNone);
        EMIT(test, SpvOpBranchConditional, any, kill, join);
        EMIT(test, SpvOpLabel, kill);
        push(test, 1u << 16 | SpvOpKill);
        EMIT(test, SpvOpLabel, join);
        EMIT(test, SpvOpBranch, original_label);
        EMIT(test, SpvOpLabel, original_label);
    }
}

bool spirv_emulate_clip(const uint32_t *words, size_t count, enum clip_role role, uint32_t location,
                        uint32_t clip_count, struct spirv_code *out)
{
    if (clip_count == 0 || clip_count > 8)
        return false;
    struct module m;
    if (!load(&m, words, count))
        return false;
    struct analysis a;
    analyze(&m, &a);
    uint32_t keep = 0;
    if (role == CLIP_PRODUCER) {
        uint32_t length = 0;
        const struct distance_var *clip = clip_output(&m, &a, &length);
        if (!clip || length != clip_count) {
            unload(&m);
            return false;
        }
        keep = clip->id;
        m.w[clip->decoration + 2] = SpvDecorationLocation;
        m.w[clip->decoration + 3] = location;
    }
    strip(&m, &a, keep);
    if (role == CLIP_CONSUMER)
        add_clip_test(&m, location, clip_count);
    bool done = finish(&m, out);
    unload(&m);
    return done;
}

struct newer_feature {
    uint32_t value;
    const char *extension;
    const char *alternative;
};

#define PHYSICAL_STORAGE_BUFFER "SPV_EXT_physical_storage_buffer", "SPV_KHR_physical_storage_buffer"

static const struct newer_feature newer_opcodes[] = {
    {SpvOpCopyLogical, NULL, NULL},
    {SpvOpPtrEqual, NULL, NULL},
    {SpvOpPtrNotEqual, NULL, NULL},
    {SpvOpPtrDiff, NULL, NULL},
    {SpvOpDemoteToHelperInvocation, "SPV_EXT_demote_to_helper_invocation", NULL},
    {SpvOpSDot, "SPV_KHR_integer_dot_product", NULL},
    {SpvOpUDot, "SPV_KHR_integer_dot_product", NULL},
    {SpvOpSUDot, "SPV_KHR_integer_dot_product", NULL},
    {SpvOpSDotAccSat, "SPV_KHR_integer_dot_product", NULL},
    {SpvOpUDotAccSat, "SPV_KHR_integer_dot_product", NULL},
    {SpvOpSUDotAccSat, "SPV_KHR_integer_dot_product", NULL},
    {SpvOpDecorateString, "SPV_GOOGLE_decorate_string", "SPV_GOOGLE_hlsl_functionality1"},
    {SpvOpMemberDecorateString, "SPV_GOOGLE_decorate_string", "SPV_GOOGLE_hlsl_functionality1"},
};

static const struct newer_feature newer_capabilities[] = {
    {SpvCapabilityShaderLayer, NULL, NULL},
    {SpvCapabilityShaderViewportIndex, NULL, NULL},
    {SpvCapabilityUniformDecoration, NULL, NULL},
    {SpvCapabilityStorageBuffer8BitAccess, "SPV_KHR_8bit_storage", NULL},
    {SpvCapabilityUniformAndStorageBuffer8BitAccess, "SPV_KHR_8bit_storage", NULL},
    {SpvCapabilityStoragePushConstant8, "SPV_KHR_8bit_storage", NULL},
    {SpvCapabilityDenormPreserve, "SPV_KHR_float_controls", NULL},
    {SpvCapabilityDenormFlushToZero, "SPV_KHR_float_controls", NULL},
    {SpvCapabilitySignedZeroInfNanPreserve, "SPV_KHR_float_controls", NULL},
    {SpvCapabilityRoundingModeRTE, "SPV_KHR_float_controls", NULL},
    {SpvCapabilityRoundingModeRTZ, "SPV_KHR_float_controls", NULL},
    {SpvCapabilityShaderNonUniform, "SPV_EXT_descriptor_indexing", NULL},
    {SpvCapabilityRuntimeDescriptorArray, "SPV_EXT_descriptor_indexing", NULL},
    {SpvCapabilityInputAttachmentArrayDynamicIndexing, "SPV_EXT_descriptor_indexing", NULL},
    {SpvCapabilityUniformTexelBufferArrayDynamicIndexing, "SPV_EXT_descriptor_indexing", NULL},
    {SpvCapabilityStorageTexelBufferArrayDynamicIndexing, "SPV_EXT_descriptor_indexing", NULL},
    {SpvCapabilityUniformBufferArrayNonUniformIndexing, "SPV_EXT_descriptor_indexing", NULL},
    {SpvCapabilitySampledImageArrayNonUniformIndexing, "SPV_EXT_descriptor_indexing", NULL},
    {SpvCapabilityStorageBufferArrayNonUniformIndexing, "SPV_EXT_descriptor_indexing", NULL},
    {SpvCapabilityStorageImageArrayNonUniformIndexing, "SPV_EXT_descriptor_indexing", NULL},
    {SpvCapabilityInputAttachmentArrayNonUniformIndexing, "SPV_EXT_descriptor_indexing", NULL},
    {SpvCapabilityUniformTexelBufferArrayNonUniformIndexing, "SPV_EXT_descriptor_indexing", NULL},
    {SpvCapabilityStorageTexelBufferArrayNonUniformIndexing, "SPV_EXT_descriptor_indexing", NULL},
    {SpvCapabilityVulkanMemoryModel, "SPV_KHR_vulkan_memory_model", NULL},
    {SpvCapabilityVulkanMemoryModelDeviceScope, "SPV_KHR_vulkan_memory_model", NULL},
    {SpvCapabilityPhysicalStorageBufferAddresses, PHYSICAL_STORAGE_BUFFER},
    {SpvCapabilityDemoteToHelperInvocation, "SPV_EXT_demote_to_helper_invocation", NULL},
    {SpvCapabilityDotProductInputAll, "SPV_KHR_integer_dot_product", NULL},
    {SpvCapabilityDotProductInput4x8Bit, "SPV_KHR_integer_dot_product", NULL},
    {SpvCapabilityDotProductInput4x8BitPacked, "SPV_KHR_integer_dot_product", NULL},
    {SpvCapabilityDotProduct, "SPV_KHR_integer_dot_product", NULL},
};

static const struct newer_feature newer_decorations[] = {
    {SpvDecorationUniformId, NULL, NULL},
    {SpvDecorationNoSignedWrap, "SPV_KHR_no_integer_wrap_decoration", NULL},
    {SpvDecorationNoUnsignedWrap, "SPV_KHR_no_integer_wrap_decoration", NULL},
    {SpvDecorationNonUniform, "SPV_EXT_descriptor_indexing", NULL},
    {SpvDecorationRestrictPointer, PHYSICAL_STORAGE_BUFFER},
    {SpvDecorationAliasedPointer, PHYSICAL_STORAGE_BUFFER},
    {SpvDecorationCounterBuffer, "SPV_GOOGLE_hlsl_functionality1", NULL},
    {SpvDecorationUserSemantic, "SPV_GOOGLE_hlsl_functionality1", NULL},
};

#define NEWER_LOOP_CONTROLS                                                                                   \
    (SpvLoopControlMinIterationsMask | SpvLoopControlMaxIterationsMask | SpvLoopControlIterationMultipleMask | \
     SpvLoopControlPeelCountMask | SpvLoopControlPartialCountMask)
#define NEWER_IMAGE_OPERANDS \
    (SpvImageOperandsSignExtendMask | SpvImageOperandsZeroExtendMask | SpvImageOperandsNontemporalMask)

static bool declares_extension(const struct module *m, const char *name)
{
    if (!name)
        return false;
    size_t size = strlen(name) + 1;
    for (size_t i = 5; i < m->first_declaration; i += LENGTH(m->w[i])) {
        uint32_t length = LENGTH(m->w[i]);
        if (OPCODE(m->w[i]) == SpvOpExtension && (length - 1) * sizeof(uint32_t) >= size &&
            !memcmp(&m->w[i + 1], name, size))
            return true;
    }
    return false;
}

static bool names_prefix(const uint32_t *words, uint32_t count, const char *prefix)
{
    size_t size = strlen(prefix);
    return count * sizeof(uint32_t) > size && !memcmp(words, prefix, size);
}

static bool available_in_1_3(const struct module *m, const struct newer_feature *features, size_t count,
                             uint32_t value)
{
    for (size_t i = 0; i < count; i++) {
        if (features[i].value == value)
            return declares_extension(m, features[i].extension) || declares_extension(m, features[i].alternative);
    }
    return true;
}

#define AVAILABLE(m, table, value) available_in_1_3(m, table, sizeof(table) / sizeof(table[0]), value)

static bool declares_capability(const struct module *m, uint32_t capability)
{
    for (size_t i = 5; i < m->first_declaration; i += LENGTH(m->w[i])) {
        if (OPCODE(m->w[i]) == SpvOpCapability && LENGTH(m->w[i]) >= 2 && m->w[i + 1] == capability)
            return true;
    }
    return false;
}

static uint32_t image_operands_at(uint32_t op)
{
    switch (op) {
    case SpvOpImageWrite:
        return 4;
    case SpvOpImageSampleImplicitLod:
    case SpvOpImageSampleExplicitLod:
    case SpvOpImageSampleProjImplicitLod:
    case SpvOpImageSampleProjExplicitLod:
    case SpvOpImageFetch:
    case SpvOpImageRead:
    case SpvOpImageSparseSampleImplicitLod:
    case SpvOpImageSparseSampleExplicitLod:
    case SpvOpImageSparseSampleProjImplicitLod:
    case SpvOpImageSparseSampleProjExplicitLod:
    case SpvOpImageSparseFetch:
    case SpvOpImageSparseRead:
        return 5;
    case SpvOpImageSampleDrefImplicitLod:
    case SpvOpImageSampleDrefExplicitLod:
    case SpvOpImageSampleProjDrefImplicitLod:
    case SpvOpImageSampleProjDrefExplicitLod:
    case SpvOpImageGather:
    case SpvOpImageDrefGather:
    case SpvOpImageSparseSampleDrefImplicitLod:
    case SpvOpImageSparseSampleDrefExplicitLod:
    case SpvOpImageSparseSampleProjDrefImplicitLod:
    case SpvOpImageSparseSampleProjDrefExplicitLod:
    case SpvOpImageSparseGather:
    case SpvOpImageSparseDrefGather:
        return 6;
    default:
        return 0;
    }
}

static bool instr_uses_id_operand(const uint32_t *ins, uint32_t target_id)
{
    uint32_t wc = LENGTH(ins[0]);
    uint32_t op = OPCODE(ins[0]);

    switch (op) {
    case SpvOpLoad:
    case SpvOpCompositeExtract:
    case SpvOpArrayLength:
    case SpvOpGenericCastToPtrExplicit:
        return wc > 3 && ins[3] == target_id;
    case SpvOpVariable:
    case SpvOpFunction:
        return wc > 4 && ins[4] == target_id;
    case SpvOpStore:
    case SpvOpCopyMemory:
    case SpvOpLoopMerge:
    case SpvOpSwitch:
        return (wc > 1 && ins[1] == target_id) || (wc > 2 && ins[2] == target_id);
    case SpvOpVectorShuffle:
    case SpvOpCompositeInsert:
    case SpvOpSDot:
    case SpvOpUDot:
    case SpvOpSUDot:
        return (wc > 3 && ins[3] == target_id) || (wc > 4 && ins[4] == target_id);
    case SpvOpExtInst:
    case SpvOpExtInstWithForwardRefsKHR:
    case SpvOpGroupIAdd:
    case SpvOpGroupFAdd:
    case SpvOpGroupFMin:
    case SpvOpGroupUMin:
    case SpvOpGroupSMin:
    case SpvOpGroupFMax:
    case SpvOpGroupUMax:
    case SpvOpGroupSMax:
    case SpvOpGroupIMulKHR:
    case SpvOpGroupFMulKHR:
    case SpvOpGroupBitwiseAndKHR:
    case SpvOpGroupBitwiseOrKHR:
    case SpvOpGroupBitwiseXorKHR:
    case SpvOpGroupLogicalAndKHR:
    case SpvOpGroupLogicalOrKHR:
    case SpvOpGroupLogicalXorKHR:
    case SpvOpGroupNonUniformBallotBitCount:
    case SpvOpGroupNonUniformIAdd:
    case SpvOpGroupNonUniformFAdd:
    case SpvOpGroupNonUniformIMul:
    case SpvOpGroupNonUniformFMul:
    case SpvOpGroupNonUniformSMin:
    case SpvOpGroupNonUniformUMin:
    case SpvOpGroupNonUniformFMin:
    case SpvOpGroupNonUniformSMax:
    case SpvOpGroupNonUniformUMax:
    case SpvOpGroupNonUniformFMax:
    case SpvOpGroupNonUniformBitwiseAnd:
    case SpvOpGroupNonUniformBitwiseOr:
    case SpvOpGroupNonUniformBitwiseXor:
    case SpvOpGroupNonUniformLogicalAnd:
    case SpvOpGroupNonUniformLogicalOr:
    case SpvOpGroupNonUniformLogicalXor:
        if (wc > 3 && ins[3] == target_id)
            return true;
        for (uint32_t k = 5; k < wc; k++) {
            if (ins[k] == target_id)
                return true;
        }
        return false;
    case SpvOpCopyMemorySized:
    case SpvOpBranchConditional:
        return (wc > 1 && ins[1] == target_id) || (wc > 2 && ins[2] == target_id) ||
               (wc > 3 && ins[3] == target_id);
    case SpvOpSDotAccSat:
    case SpvOpUDotAccSat:
    case SpvOpSUDotAccSat:
        return (wc > 3 && ins[3] == target_id) || (wc > 4 && ins[4] == target_id) ||
               (wc > 5 && ins[5] == target_id);
    case SpvOpSelectionMerge:
    case SpvOpLifetimeStart:
    case SpvOpLifetimeStop:
        return wc > 1 && ins[1] == target_id;
    case SpvOpLine:
    case SpvOpNoLine:
        return false;
    default: {
        uint32_t mask_idx = image_operands_at(op);
        for (uint32_t k = 1; k < wc; k++) {
            if (k == mask_idx)
                continue;
            if (ins[k] == target_id)
                return true;
        }
        return false;
    }
    }
}

static uint32_t memory_access_words(uint32_t mask)
{
    uint32_t words = 1;
    if (mask & SpvMemoryAccessAlignedMask)
        words++;
    if (mask & SpvMemoryAccessMakePointerAvailableMask)
        words++;
    if (mask & SpvMemoryAccessMakePointerVisibleMask)
        words++;
    return words;
}

static bool selects_scalar_vector_or_pointer(const struct module *m, uint32_t type)
{
    size_t d = definition(m, type);
    if (!d)
        return false;
    switch (OPCODE(m->w[d])) {
    case SpvOpTypeBool:
    case SpvOpTypeInt:
    case SpvOpTypeFloat:
    case SpvOpTypeVector:
    case SpvOpTypePointer:
        return true;
    default:
        return false;
    }
}

static bool valid_in_1_3(const struct module *m, size_t i)
{
    uint32_t op = OPCODE(m->w[i]);
    uint32_t length = LENGTH(m->w[i]);
    if (!AVAILABLE(m, newer_opcodes, op))
        return false;
    switch (op) {
    case SpvOpMemoryModel:
        return length >= 3 && m->w[i + 2] == SpvMemoryModelGLSL450;
    case SpvOpCapability:
        return length >= 2 && AVAILABLE(m, newer_capabilities, m->w[i + 1]);
    case SpvOpExecutionModeId:
        return length >= 3 && m->w[i + 2] != SpvExecutionModeLocalSizeId;
    case SpvOpDecorate:
    case SpvOpDecorateId:
    case SpvOpDecorateString:
        if (length < 3 || !AVAILABLE(m, newer_decorations, m->w[i + 2]))
            return false;
        if (m->w[i + 2] == SpvDecorationNonWritable) {
            size_t d = definition(m, m->w[i + 1]);
            if (!d || (OPCODE(m->w[d]) == SpvOpVariable &&
                       (LENGTH(m->w[d]) < 4 || m->w[d + 3] == SpvStorageClassPrivate ||
                        m->w[d + 3] == SpvStorageClassFunction)))
                return false;
            if (OPCODE(m->w[d]) == SpvOpFunctionParameter) {
                size_t type = LENGTH(m->w[d]) >= 3 ? definition(m, m->w[d + 1]) : 0;
                if (!type || OPCODE(m->w[type]) != SpvOpTypePointer || LENGTH(m->w[type]) < 4 ||
                    m->w[type + 2] == SpvStorageClassPrivate || m->w[type + 2] == SpvStorageClassFunction)
                    return false;
            }
        }
        return true;
    case SpvOpMemberDecorate:
    case SpvOpMemberDecorateString:
        return length >= 4 && AVAILABLE(m, newer_decorations, m->w[i + 3]);
    case SpvOpLoopMerge:
        return length >= 4 && !(m->w[i + 3] & NEWER_LOOP_CONTROLS);
    case SpvOpSelect:
        return length >= 6 && selects_scalar_vector_or_pointer(m, m->w[i + 1]);
    case SpvOpSpecConstantOp:
        return length >= 5 && (m->w[i + 3] != SpvOpUConvert ||
                               declares_capability(m, SpvCapabilityKernel) ||
                               declares_extension(m, "SPV_AMD_gpu_shader_int16"));
    case SpvOpExtInstImport:
        return length >= 3 && (!names_prefix(&m->w[i + 2], length - 2, "NonSemantic.") ||
                               declares_extension(m, "SPV_KHR_non_semantic_info"));
    case SpvOpCopyMemory:
    case SpvOpCopyMemorySized: {
        uint32_t at = op == SpvOpCopyMemory ? 3 : 4;
        return length <= at || at + memory_access_words(m->w[i + at]) >= length;
    }
    default: {
        uint32_t at = image_operands_at(op);
        return !at || length <= at || !(m->w[i + at] & NEWER_IMAGE_OPERANDS);
    }
    }
}

static bool variable_storage(const struct module *m, uint32_t id, uint32_t *storage)
{
    size_t d = definition(m, id);
    if (!d || OPCODE(m->w[d]) != SpvOpVariable)
        return false;
    *storage = m->w[d + 3];
    return true;
}

static void trim_entry_interfaces(struct module *m)
{
    for (size_t i = 5; i < m->first_declaration; i += LENGTH(m->w[i])) {
        if (OPCODE(m->w[i]) != SpvOpEntryPoint)
            continue;
        uint32_t length = LENGTH(m->w[i]);
        if (length < 4)
            continue;
        uint32_t first = 3 + string_words(&m->w[i + 3], length - 3);
        for (uint32_t k = first; k < length; k++) {
            uint32_t id = m->w[i + k];
            uint32_t storage;
            if (id < m->original_bound && variable_storage(m, id, &storage) &&
                storage != SpvStorageClassInput && storage != SpvStorageClassOutput)
                m->interface_remove[id] = 1;
        }
    }
}
uint32_t spirv_version(const uint32_t *words, size_t count)
{
    if (count < 5 || words[0] != SpvMagicNumber)
        return 0;
    return words[1];
}

bool spirv_cap_version(const uint32_t *words, size_t count, struct spirv_code *out)
{
    if (count < 5 || words[0] != SpvMagicNumber || words[1] <= VERSION_1_3)
        return false;
    struct module m;
    if (!load(&m, words, count))
        return false;
    for (size_t i = 5; i < m.count; i += LENGTH(m.w[i])) {
        if (!valid_in_1_3(&m, i)) {
            unload(&m);
            return false;
        }
    }
    for (size_t i = 5; i < m.count; i += LENGTH(m.w[i])) {
        if (OPCODE(m.w[i]) == SpvOpTerminateInvocation)
            m.w[i] = (LENGTH(m.w[i]) << 16) | SpvOpKill;
    }
    trim_entry_interfaces(&m);
    m.w[1] = VERSION_1_3;
    bool done = finish(&m, out);
    unload(&m);
    return done;
}

/*
 * Some Mali/Venus drivers ignore OpDecorate ... Component <c> on stage input variables and read
 * component 0 instead. Rewrite Vertex-stage 32-bit Input variables with Component c != 0 (when no
 * other Input shares the Location and reused types precede the variable) to vec4 and extract or
 * shuffle the requested component(s) at each OpLoad.
 */
struct comp_input {
    uint32_t var_id;
    uint32_t location;
    uint32_t component;
    uint32_t ncomp;
    uint32_t orig_type;
    uint32_t elem_type;
    uint32_t vec4_type;
    size_t dec_offset;
    size_t var_offset;
    bool valid;
};

static bool input_location_span(const struct module *m, uint32_t type, int depth, uint32_t *span)
{
    size_t d = definition(m, type);
    if (!d || depth > 8)
        return false;
    uint32_t op = OPCODE(m->w[d]);
    uint32_t len = LENGTH(m->w[d]);
    switch (op) {
    case SpvOpTypeFloat:
    case SpvOpTypeInt:
        *span = 1;
        return true;
    case SpvOpTypeVector: {
        if (len < 4)
            return false;
        size_t elem = definition(m, m->w[d + 2]);
        if (!elem || LENGTH(m->w[elem]) < 3)
            return false;
        uint32_t eop = OPCODE(m->w[elem]);
        bool wide = (eop == SpvOpTypeFloat || eop == SpvOpTypeInt) && m->w[elem + 2] == 64;
        *span = (wide && m->w[d + 3] > 2) ? 2 : 1;
        return true;
    }
    case SpvOpTypeArray: {
        uint32_t count = 0, elem_span = 0;
        if (len < 4 || !constant_value(m, m->w[d + 3], &count) ||
            !input_location_span(m, m->w[d + 2], depth + 1, &elem_span))
            return false;
        if (count && elem_span > UINT32_MAX / count)
            return false;
        *span = count * elem_span;
        return true;
    }
    case SpvOpTypeMatrix: {
        uint32_t col_span = 0;
        if (len < 4 || !input_location_span(m, m->w[d + 2], depth + 1, &col_span))
            return false;
        uint32_t cols = m->w[d + 3];
        if (cols && col_span > UINT32_MAX / cols)
            return false;
        *span = cols * col_span;
        return true;
    }
    case SpvOpTypeStruct: {
        uint32_t total = 0;
        for (uint32_t i = 2; i < len; i++) {
            uint32_t mspan = 0;
            if (!input_location_span(m, m->w[d + i], depth + 1, &mspan))
                return false;
            if (mspan > UINT32_MAX - total)
                return false;
            total += mspan;
        }
        *span = total;
        return true;
    }
    default:
        return false;
    }
}

static bool direct_decoration(const struct module *m, uint32_t id, uint32_t decoration, uint32_t *value)
{
    for (size_t i = 5; i < m->first_declaration; i += LENGTH(m->w[i])) {
        if (OPCODE(m->w[i]) == SpvOpDecorate && LENGTH(m->w[i]) >= 3 &&
            m->w[i + 1] == id && m->w[i + 2] == decoration) {
            if (value) {
                if (LENGTH(m->w[i]) < 4)
                    return false;
                *value = m->w[i + 3];
            }
            return true;
        }
    }
    return false;
}

static bool var_decoration(const struct module *m, uint32_t id, uint32_t decoration, uint32_t *value)
{
    if (direct_decoration(m, id, decoration, value))
        return true;
    for (size_t i = 5; i < m->first_declaration; i += LENGTH(m->w[i])) {
        if (OPCODE(m->w[i]) == SpvOpGroupDecorate && LENGTH(m->w[i]) >= 3) {
            uint32_t group_id = m->w[i + 1];
            for (uint32_t k = 2; k < LENGTH(m->w[i]); k++) {
                if (m->w[i + k] == id) {
                    if (direct_decoration(m, group_id, decoration, value))
                        return true;
                    break;
                }
            }
        }
    }
    return false;
}

static bool location_conflicts(const struct module *m, uint32_t var_id, uint32_t loc)
{
    for (size_t i = m->first_declaration; i < m->first_function; i += LENGTH(m->w[i])) {
        if (OPCODE(m->w[i]) != SpvOpVariable || LENGTH(m->w[i]) < 4)
            continue;
        if (m->w[i + 3] != SpvStorageClassInput)
            continue;
        uint32_t uid = m->w[i + 2];
        if (uid == var_id)
            continue;
        if (var_decoration(m, uid, SpvDecorationBuiltIn, NULL))
            continue;
        uint32_t storage = 0, pointee = 0;
        if (!pointer_parts(m, m->w[i + 1], &storage, &pointee) || storage != SpvStorageClassInput)
            return true;
        uint32_t uloc = 0;
        if (var_decoration(m, uid, SpvDecorationLocation, &uloc)) {
            uint32_t span = 0;
            if (!input_location_span(m, pointee, 0, &span)) {
                if (uloc <= loc)
                    return true;
            } else if (uloc <= loc && loc - uloc < span) {
                return true;
            }
            continue;
        }
        size_t sdef = definition(m, pointee);
        if (!sdef || OPCODE(m->w[sdef]) != SpvOpTypeStruct)
            return true;
        bool saw_member_loc = false;
        for (size_t j = 5; j < m->first_declaration; j += LENGTH(m->w[j])) {
            if (OPCODE(m->w[j]) == SpvOpMemberDecorate && LENGTH(m->w[j]) >= 5 &&
                m->w[j + 1] == pointee && m->w[j + 3] == SpvDecorationLocation) {
                saw_member_loc = true;
                uint32_t mem = m->w[j + 2];
                uint32_t mloc = m->w[j + 4];
                uint32_t mspan = 0;
                if (mem >= LENGTH(m->w[sdef]) - 2 ||
                    !input_location_span(m, m->w[sdef + 2 + mem], 0, &mspan)) {
                    if (mloc <= loc)
                        return true;
                } else if (mloc <= loc && loc - mloc < mspan) {
                    return true;
                }
            } else if (OPCODE(m->w[j]) == SpvOpGroupMemberDecorate && LENGTH(m->w[j]) >= 4) {
                uint32_t mloc = 0;
                if (!direct_decoration(m, m->w[j + 1], SpvDecorationLocation, &mloc))
                    continue;
                for (uint32_t k = 2; k + 1 < LENGTH(m->w[j]); k += 2) {
                    if (m->w[j + k] != pointee)
                        continue;
                    saw_member_loc = true;
                    uint32_t mem = m->w[j + k + 1];
                    uint32_t mspan = 0;
                    if (mem >= LENGTH(m->w[sdef]) - 2 ||
                        !input_location_span(m, m->w[sdef + 2 + mem], 0, &mspan)) {
                        if (mloc <= loc)
                            return true;
                    } else if (mloc <= loc && loc - mloc < mspan) {
                        return true;
                    }
                }
            }
        }
        if (!saw_member_loc && !var_decoration(m, pointee, SpvDecorationBlock, NULL))
            return true;
    }
    return false;
}

bool spirv_fix_component_inputs(const uint32_t *words, size_t count, struct spirv_code *out)
{
    if (count < 5 || words[0] != SpvMagicNumber)
        return false;
    bool has_comp = false;
    bool has_entry = false;
    bool all_vertex = true;
    for (size_t i = 5; i < count;) {
        uint32_t w = words[i];
        uint32_t wc = LENGTH(w);
        if (!wc || i + wc > count)
            return false;
        uint32_t op = OPCODE(w);
        if (is_declaration(op))
            break;
        if (op == SpvOpEntryPoint) {
            has_entry = true;
            if (wc < 4 ||
                (words[i + 1] != SpvExecutionModelVertex && words[i + 1] != SpvExecutionModelFragment))
                all_vertex = false;
        } else if (op == SpvOpDecorate && wc >= 4 && words[i + 2] == SpvDecorationComponent && words[i + 3] != 0) {
            has_comp = true;
        }
        i += wc;
    }
    if (!has_comp || !has_entry || !all_vertex)
        return false;

    struct module m;
    if (!load(&m, words, count))
        return false;

    struct comp_input inputs[32];
    uint32_t n_inputs = 0;
    for (size_t i = 5; i < m.first_declaration && n_inputs < 32; i += LENGTH(m.w[i])) {
        if (OPCODE(m.w[i]) != SpvOpDecorate || LENGTH(m.w[i]) < 4)
            continue;
        if (m.w[i + 2] != SpvDecorationComponent || m.w[i + 3] == 0 || m.w[i + 3] > 3)
            continue;
        uint32_t var_id = m.w[i + 1];
        size_t vdef = definition(&m, var_id);
        if (!vdef || OPCODE(m.w[vdef]) != SpvOpVariable || LENGTH(m.w[vdef]) != 4)
            continue;
        if (m.w[vdef + 3] != SpvStorageClassInput)
            continue;
        if (var_decoration(&m, var_id, SpvDecorationBuiltIn, NULL))
            continue;
        uint32_t loc = 0;
        if (!var_decoration(&m, var_id, SpvDecorationLocation, &loc))
            continue;
        uint32_t storage = 0, pointee = 0;
        if (!pointer_parts(&m, m.w[vdef + 1], &storage, &pointee) || storage != SpvStorageClassInput)
            continue;
        size_t pdef = definition(&m, pointee);
        if (!pdef)
            continue;
        uint32_t elem_type = 0, ncomp = 0;
        if (OPCODE(m.w[pdef]) == SpvOpTypeFloat || OPCODE(m.w[pdef]) == SpvOpTypeInt) {
            elem_type = pointee;
            ncomp = 1;
        } else if (OPCODE(m.w[pdef]) == SpvOpTypeVector && LENGTH(m.w[pdef]) >= 4) {
            elem_type = m.w[pdef + 2];
            ncomp = m.w[pdef + 3];
        }
        size_t edef = elem_type ? definition(&m, elem_type) : 0;
        if (!edef || edef >= vdef)
            continue;
        uint32_t eop = OPCODE(m.w[edef]);
        uint32_t elen = LENGTH(m.w[edef]);
        bool ok_elem = (eop == SpvOpTypeFloat && elen == 3 && m.w[edef + 2] == 32) ||
                       (eop == SpvOpTypeInt && elen == 4 && m.w[edef + 2] == 32);
        if (!ok_elem || ncomp < 1 || ncomp > 3 || m.w[i + 3] + ncomp > 4)
            continue;
        if (location_conflicts(&m, var_id, loc))
            continue;
        bool dup = false;
        for (uint32_t v = 0; v < n_inputs; v++) {
            if (inputs[v].var_id == var_id) {
                inputs[v].valid = false;
                dup = true;
                break;
            }
        }
        if (dup)
            continue;
        inputs[n_inputs++] = (struct comp_input){
            .var_id = var_id,
            .location = loc,
            .component = m.w[i + 3],
            .ncomp = ncomp,
            .orig_type = pointee,
            .elem_type = elem_type,
            .dec_offset = i,
            .var_offset = vdef,
            .valid = true,
        };
    }

    if (!n_inputs) {
        unload(&m);
        return false;
    }

    /* Verify every function-body use of each candidate variable is a direct OpLoad. */
    for (size_t i = m.first_function; i < m.count; i += LENGTH(m.w[i])) {
        uint32_t op = OPCODE(m.w[i]);
        uint32_t wc = LENGTH(m.w[i]);
        if (op == SpvOpLoad && wc >= 4)
            continue;
        for (uint32_t v = 0; v < n_inputs; v++) {
            if (inputs[v].valid && instr_uses_id_operand(&m.w[i], inputs[v].var_id))
                inputs[v].valid = false;
        }
    }

    uint32_t active = 0;
    for (uint32_t v = 0; v < n_inputs; v++) {
        if (!inputs[v].valid)
            continue;
        size_t vdef = inputs[v].var_offset;
        size_t edef = definition(&m, inputs[v].elem_type);
        uint32_t vec_ops[2] = {inputs[v].elem_type, 4};
        uint32_t vec4 = find_type(&m, SpvOpTypeVector, vec_ops, 2);
        size_t v4def = vec4 ? definition(&m, vec4) : 0;
        if (v4def >= vdef) {
            inputs[v].valid = false;
            continue;
        }
        uint32_t ptr4 = 0;
        if (vec4) {
            uint32_t ptr_ops[2] = {SpvStorageClassInput, vec4};
            ptr4 = find_type(&m, SpvOpTypePointer, ptr_ops, 2);
            size_t p4def = ptr4 ? definition(&m, ptr4) : 0;
            if (p4def >= vdef) {
                inputs[v].valid = false;
                continue;
            }
        }
        if (!vec4)
            vec4 = add_type(&m, edit(&m, edef, AFTER), SpvOpTypeVector, vec_ops, 2);
        if (!ptr4) {
            uint32_t ptr_ops[2] = {SpvStorageClassInput, vec4};
            struct words *where = v4def ? edit(&m, v4def, AFTER) : edit(&m, edef, AFTER);
            ptr4 = add_type(&m, where, SpvOpTypePointer, ptr_ops, 2);
        }
        active++;
        inputs[v].vec4_type = vec4;
        m.w[vdef + 1] = ptr4;
        edit(&m, inputs[v].dec_offset, INSTEAD);
    }

    if (!active) {
        unload(&m);
        return false;
    }

    for (size_t i = m.first_function; i < m.count; i += LENGTH(m.w[i])) {
        if (OPCODE(m.w[i]) != SpvOpLoad || LENGTH(m.w[i]) < 4)
            continue;
        uint32_t ptr_id = m.w[i + 3];
        const struct comp_input *ci = NULL;
        for (uint32_t v = 0; v < n_inputs; v++) {
            if (inputs[v].valid && inputs[v].var_id == ptr_id) {
                ci = &inputs[v];
                break;
            }
        }
        if (!ci)
            continue;
        uint32_t orig_res = m.w[i + 2];
        uint32_t tmp = new_id(&m);
        m.w[i + 1] = ci->vec4_type;
        m.w[i + 2] = tmp;
        struct words *after = edit(&m, i, AFTER);
        if (ci->ncomp == 1) {
            EMIT(after, SpvOpCompositeExtract, ci->orig_type, orig_res, tmp, ci->component);
        } else {
            uint32_t ops[7] = {ci->orig_type, orig_res, tmp, tmp, ci->component, ci->component + 1, ci->component + 2};
            emit(after, SpvOpVectorShuffle, 4 + ci->ncomp, ops);
        }
    }

    bool done = finish(&m, out);
    unload(&m);
    return done;
}

bool spirv_has_vertex_stage(const uint32_t *words, size_t count)
{
    if (!words || count < 5 || words[0] != SpvMagicNumber)
        return false;
    for (size_t i = 5; i < count;) {
        uint32_t w = words[i];
        uint32_t wc = LENGTH(w);
        if (!wc || i + wc > count)
            return false;
        uint32_t op = OPCODE(w);
        if (is_declaration(op))
            break;
        if (op == SpvOpEntryPoint && wc >= 4 && words[i + 1] == SpvExecutionModelVertex)
            return true;
        i += wc;
    }
    return false;
}

static void classify_interface_var(const struct module *m, uint32_t var_id, bool *in_vertex, bool *in_other)
{
    *in_vertex = false;
    *in_other = false;
    for (size_t i = 5; i < m->first_declaration; i += LENGTH(m->w[i])) {
        if (OPCODE(m->w[i]) != SpvOpEntryPoint)
            continue;
        uint32_t wc = LENGTH(m->w[i]);
        if (wc < 4)
            continue;
        uint32_t model = m->w[i + 1];
        uint32_t first = 3 + string_words(&m->w[i + 3], wc - 3);
        for (uint32_t k = first; k < wc; k++) {
            if (m->w[i + k] == var_id) {
                if (model == SpvExecutionModelVertex)
                    *in_vertex = true;
                else
                    *in_other = true;
            }
        }
    }
}

struct rb_input {
    uint32_t var_id;
    uint32_t ncomp;
    uint32_t orig_type;
    uint32_t elem_type;
    uint32_t load_type;
    size_t var_offset;
};

static bool location_range_hits_mask(const struct module *m, uint32_t loc, uint32_t type, uint64_t location_mask,
                                     uint32_t max_loc, uint32_t *out_span)
{
    uint32_t span = 0;
    if (!input_location_span(m, type, 0, &span) || span == 0) {
        if (out_span)
            *out_span = 0;
        return loc <= max_loc;
    }
    if (out_span)
        *out_span = span;
    for (uint32_t k = 0; k < span; k++) {
        if (k > 63 || loc > 63 - k)
            break;
        if (location_mask & (1ull << (loc + k)))
            return true;
    }
    return false;
}

enum spirv_rb_result spirv_swap_vertex_rb(const uint32_t *words, size_t count, uint64_t location_mask,
                                          struct spirv_code *out)
{
    if (!location_mask)
        return SPIRV_RB_NONE;
    if (!words || !out || count < 5 || count > SIZE_MAX / sizeof(uint32_t) || words[0] != SpvMagicNumber)
        return SPIRV_RB_UNSUPPORTED;

    bool has_decl = false;
    bool has_func = false;
    for (size_t i = 5; i < count;) {
        uint32_t w = words[i];
        uint32_t wc = LENGTH(w);
        if (!wc || i + wc > count)
            return SPIRV_RB_UNSUPPORTED;
        uint32_t op = OPCODE(w);
        if (is_declaration(op))
            has_decl = true;
        if (op == SpvOpFunction)
            has_func = true;
        i += wc;
    }

    if (!spirv_has_vertex_stage(words, count))
        return SPIRV_RB_NONE;
    if (words[3] == 0 || words[3] > (1u << 22) || !has_decl || !has_func)
        return SPIRV_RB_UNSUPPORTED;

    struct module m;
    if (!load(&m, words, count))
        return SPIRV_RB_OOM;

    uint32_t max_loc = 0;
    for (uint32_t b = 0; b < 64; b++) {
        if (location_mask & (1ull << b))
            max_loc = b;
    }

    struct rb_input inputs[32];
    uint32_t n_inputs = 0;
    for (size_t i = m.first_declaration; i < m.first_function; i += LENGTH(m.w[i])) {
        uint32_t wc = LENGTH(m.w[i]);
        if (OPCODE(m.w[i]) != SpvOpVariable || wc < 4 || m.w[i + 3] != SpvStorageClassInput)
            continue;
        uint32_t var_id = m.w[i + 2];
        bool in_vertex = false;
        bool in_other = false;
        classify_interface_var(&m, var_id, &in_vertex, &in_other);
        if (!in_vertex)
            continue;
        if (var_decoration(&m, var_id, SpvDecorationBuiltIn, NULL))
            continue;

        uint32_t storage = 0, pointee = 0;
        bool have_ptr = pointer_parts(&m, m.w[i + 1], &storage, &pointee) && storage == SpvStorageClassInput;
        uint32_t loc = 0;
        if (!var_decoration(&m, var_id, SpvDecorationLocation, &loc)) {
            if (have_ptr) {
                size_t sdef = definition(&m, pointee);
                if (sdef && OPCODE(m.w[sdef]) == SpvOpTypeStruct) {
                    for (size_t j = 5; j < m.first_declaration; j += LENGTH(m.w[j])) {
                        if (OPCODE(m.w[j]) == SpvOpMemberDecorate && LENGTH(m.w[j]) >= 5 &&
                            m.w[j + 1] == pointee && m.w[j + 3] == SpvDecorationLocation) {
                            uint32_t mem = m.w[j + 2];
                            uint32_t mloc = m.w[j + 4];
                            uint32_t mtype = (mem < LENGTH(m.w[sdef]) - 2) ? m.w[sdef + 2 + mem] : 0;
                            bool hits = mtype ? location_range_hits_mask(&m, mloc, mtype, location_mask, max_loc, NULL)
                                              : (mloc <= max_loc);
                            if (hits) {
                                unload(&m);
                                return SPIRV_RB_UNSUPPORTED;
                            }
                        } else if (OPCODE(m.w[j]) == SpvOpGroupMemberDecorate && LENGTH(m.w[j]) >= 4) {
                            uint32_t mloc = 0;
                            if (!direct_decoration(&m, m.w[j + 1], SpvDecorationLocation, &mloc))
                                continue;
                            for (uint32_t k = 2; k + 1 < LENGTH(m.w[j]); k += 2) {
                                if (m.w[j + k] != pointee)
                                    continue;
                                uint32_t mem = m.w[j + k + 1];
                                uint32_t mtype = (mem < LENGTH(m.w[sdef]) - 2) ? m.w[sdef + 2 + mem] : 0;
                                bool hits = mtype
                                                ? location_range_hits_mask(&m, mloc, mtype, location_mask, max_loc, NULL)
                                                : (mloc <= max_loc);
                                if (hits) {
                                    unload(&m);
                                    return SPIRV_RB_UNSUPPORTED;
                                }
                            }
                        }
                    }
                }
            }
            continue;
        }
        if (!have_ptr) {
            if (loc <= max_loc) {
                unload(&m);
                return SPIRV_RB_UNSUPPORTED;
            }
            continue;
        }
        uint32_t span = 0;
        if (!location_range_hits_mask(&m, loc, pointee, location_mask, max_loc, &span))
            continue;
        if (span != 1) {
            unload(&m);
            return SPIRV_RB_UNSUPPORTED;
        }

        if (in_other || wc != 4) {
            unload(&m);
            return SPIRV_RB_UNSUPPORTED;
        }
        uint32_t comp = 0;
        if (var_decoration(&m, var_id, SpvDecorationComponent, &comp) && comp != 0) {
            unload(&m);
            return SPIRV_RB_UNSUPPORTED;
        }
        size_t pdef = definition(&m, pointee);
        if (!pdef) {
            unload(&m);
            return SPIRV_RB_UNSUPPORTED;
        }
        uint32_t elem_type = 0, ncomp = 0;
        if (OPCODE(m.w[pdef]) == SpvOpTypeFloat) {
            elem_type = pointee;
            ncomp = 1;
        } else if (OPCODE(m.w[pdef]) == SpvOpTypeVector && LENGTH(m.w[pdef]) >= 4) {
            elem_type = m.w[pdef + 2];
            ncomp = m.w[pdef + 3];
        }
        size_t edef = elem_type ? definition(&m, elem_type) : 0;
        if (!edef || OPCODE(m.w[edef]) != SpvOpTypeFloat || LENGTH(m.w[edef]) != 3 || m.w[edef + 2] != 32 ||
            ncomp < 1 || ncomp > 4) {
            unload(&m);
            return SPIRV_RB_UNSUPPORTED;
        }
        if (ncomp <= 2 && (edef >= i || location_conflicts(&m, var_id, loc))) {
            unload(&m);
            return SPIRV_RB_UNSUPPORTED;
        }
        if (n_inputs == 32) {
            unload(&m);
            return SPIRV_RB_UNSUPPORTED;
        }
        inputs[n_inputs++] = (struct rb_input){
            .var_id = var_id,
            .ncomp = ncomp,
            .orig_type = pointee,
            .elem_type = elem_type,
            .var_offset = i,
        };
    }

    if (!n_inputs) {
        unload(&m);
        return SPIRV_RB_NONE;
    }

    bool has_load[32] = {0};
    for (size_t i = m.first_function; i < m.count; i += LENGTH(m.w[i])) {
        uint32_t op = OPCODE(m.w[i]);
        uint32_t wc = LENGTH(m.w[i]);
        if (op == SpvOpLoad && wc >= 4) {
            for (uint32_t v = 0; v < n_inputs; v++) {
                if (m.w[i + 3] == inputs[v].var_id)
                    has_load[v] = true;
            }
            continue;
        }
        for (uint32_t v = 0; v < n_inputs; v++) {
            if (instr_uses_id_operand(&m.w[i], inputs[v].var_id)) {
                unload(&m);
                return SPIRV_RB_UNSUPPORTED;
            }
        }
    }

    uint32_t active = 0;
    for (uint32_t v = 0; v < n_inputs; v++) {
        if (!has_load[v])
            continue;
        if (inputs[v].ncomp <= 2) {
            size_t vdef = inputs[v].var_offset;
            size_t edef = definition(&m, inputs[v].elem_type);
            uint32_t vec_ops[2] = {inputs[v].elem_type, 4};
            uint32_t vec4 = find_type(&m, SpvOpTypeVector, vec_ops, 2);
            size_t v4def = vec4 ? definition(&m, vec4) : 0;
            if (v4def >= vdef) {
                unload(&m);
                return SPIRV_RB_UNSUPPORTED;
            }
            uint32_t ptr4 = 0;
            if (vec4) {
                uint32_t ptr_ops[2] = {SpvStorageClassInput, vec4};
                ptr4 = find_type(&m, SpvOpTypePointer, ptr_ops, 2);
                size_t p4def = ptr4 ? definition(&m, ptr4) : 0;
                if (p4def >= vdef) {
                    unload(&m);
                    return SPIRV_RB_UNSUPPORTED;
                }
            }
            if (!vec4)
                vec4 = add_type(&m, edit(&m, edef, AFTER), SpvOpTypeVector, vec_ops, 2);
            if (!ptr4) {
                uint32_t ptr_ops[2] = {SpvStorageClassInput, vec4};
                struct words *where = v4def ? edit(&m, v4def, AFTER) : edit(&m, edef, AFTER);
                ptr4 = add_type(&m, where, SpvOpTypePointer, ptr_ops, 2);
            }
            if (m.failed) {
                unload(&m);
                return SPIRV_RB_OOM;
            }
            inputs[v].load_type = vec4;
            m.w[vdef + 1] = ptr4;
        } else {
            inputs[v].load_type = inputs[v].orig_type;
        }
        active++;
    }

    if (!active) {
        unload(&m);
        return SPIRV_RB_NONE;
    }

    for (size_t i = m.first_function; i < m.count; i += LENGTH(m.w[i])) {
        if (OPCODE(m.w[i]) != SpvOpLoad || LENGTH(m.w[i]) < 4)
            continue;
        uint32_t ptr_id = m.w[i + 3];
        const struct rb_input *rb = NULL;
        for (uint32_t v = 0; v < n_inputs; v++) {
            if (has_load[v] && inputs[v].var_id == ptr_id) {
                rb = &inputs[v];
                break;
            }
        }
        if (!rb)
            continue;
        uint32_t orig_res = m.w[i + 2];
        uint32_t tmp = new_id(&m);
        m.w[i + 1] = rb->load_type;
        m.w[i + 2] = tmp;
        struct words *after = edit(&m, i, AFTER);
        if (rb->ncomp == 1) {
            EMIT(after, SpvOpCompositeExtract, rb->orig_type, orig_res, tmp, 2);
        } else {
            uint32_t ops[8] = {rb->orig_type, orig_res, tmp, tmp, 2, 1, 0, 3};
            emit(after, SpvOpVectorShuffle, 4 + rb->ncomp, ops);
        }
    }

    if (m.failed || !finish(&m, out)) {
        unload(&m);
        return SPIRV_RB_OOM;
    }
    unload(&m);
    return SPIRV_RB_REWRITTEN;
}
