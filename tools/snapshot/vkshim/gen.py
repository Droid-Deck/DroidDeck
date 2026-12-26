#!/usr/bin/env python3
"""Generates the Vulkan snapshot shim's forwarding, deep-copy and replay code from vk.xml.

Every command gets a forwarder that holds the shim's call gate and calls the real driver. Commands that
create, destroy, bind, update or record get a deep copy of their arguments (so they can be replayed into a
fresh driver after a restore) and a replay function. Handles are copied as they are: the shim recreates
objects at their old addresses, so old handle values stay valid.

Output: vkshim_gen.h, vkshim_gen.c next to this file.
usage: gen.py <vk.xml>
"""
import os
import re
import sys
import xml.etree.ElementTree as ET

HERE = os.path.dirname(os.path.abspath(__file__))

BLOCK = ['win32', 'android', 'fuchsia', 'metal', '_ggp', 'GGP', 'screen', 'directfb', 'macos', 'ios_', 'MVK', 'NN_',
         '_vi_', 'QNX', 'cuda', 'CUDA', 'AMDX', 'sci', 'SCI', 'video', 'Video', 'OHOS', 'ohos', 'ARM_data_graph']


def for_vulkan(e):
    return 'vulkan' in (e.get('api') or 'vulkan').split(',')


def text_of(e):
    return ''.join(e.itertext())


class Member:
    def __init__(self, e):
        self.type = e.find('type').text
        self.name = e.find('name').text
        full = text_of(e)
        decl = full.split(self.name)[0]
        self.ptr = decl.count('*')
        self.const = 'const' in decl
        self.len = (e.get('altlen') or e.get('len') or '').split(',')
        self.len = [x for x in self.len if x]
        self.array = '[' in full.split(self.name, 1)[1]
        self.values = e.get('values')
        self.optional = e.get('optional', '')
        self.selector = e.get('selector')  # a union member: the member that says which of its members is used
        self.selection = (e.get('selection') or '').split(',')
        self.decl = full.strip()
        self.decl = re.sub(r'\s+', ' ', self.decl)


class Command:
    def __init__(self, e):
        p = e.find('proto')
        self.ret = p.find('type').text
        self.name = p.find('name').text
        self.params = [Member(x) for x in e.findall('param') if for_vulkan(x)]


reg = ET.parse(sys.argv[1]).getroot()
structs, unions, handles, stype_of, platform_types, objtype = {}, set(), {}, {}, set(), {}
for t in reg.find('types').findall('type'):
    cat = t.get('category')
    name = t.get('name') or (t.find('name').text if t.find('name') is not None else None)
    if t.get('alias'):
        if cat in ('struct', 'union'):
            structs.setdefault('__alias__', {})[name] = t.get('alias')
        if cat == 'handle':
            handles[name] = handles.get(t.get('alias'), 'nd')
        continue
    if cat in ('struct', 'union'):
        if not for_vulkan(t):
            continue
        ms = [Member(m) for m in t.findall('member') if for_vulkan(m)]
        structs[name] = ms
        if cat == 'union':
            unions.add(name)
        for m in ms:
            if m.name == 'sType' and m.values:
                stype_of[name] = m.values
    elif cat == 'handle':
        handles[name] = 'd' if 'VK_DEFINE_HANDLE' in text_of(t) else 'nd'
        if t.get('objtypeenum'):
            objtype[name] = t.get('objtypeenum')
    elif t.get('requires') and not cat and t.get('requires') != 'vk_platform':
        # a window system's own types; vk_platform's are C's (uint64_t), whose arrays are copied
        platform_types.add(name)
aliases = structs.pop('__alias__', {})

# What this registry's Vulkan API offers: core features and supported extensions not on the block list.
wanted_cmds, wanted_types = set(), set()
for f in reg.findall('feature'):
    if 'vulkan' not in f.get('api', 'vulkan').split(','):
        continue
    for r in f.findall('require'):
        for c in r.findall('command'):
            wanted_cmds.add(c.get('name'))
        for t in r.findall('type'):
            wanted_types.add(t.get('name'))
for x in reg.find('extensions').findall('extension'):
    if x.get('supported') in ('disabled',) or 'vulkan' not in x.get('supported', 'vulkan').split(','):
        continue
    if any(b in x.get('name') for b in BLOCK):
        continue
    if x.get('platform') and x.get('platform') not in ('wayland', 'xlib', 'xcb', 'xlib_xrandr'):
        continue
    for r in x.findall('require'):
        if not for_vulkan(r):
            continue
        for c in r.findall('command'):
            wanted_cmds.add(c.get('name'))
        for t in r.findall('type'):
            wanted_types.add(t.get('name'))

commands, cmd_alias = {}, {}
for c in reg.find('commands').findall('command'):
    if c.get('alias'):
        cmd_alias[c.get('name')] = c.get('alias')
        continue
    if not for_vulkan(c):
        continue
    cmd = Command(c)
    commands[cmd.name] = cmd
names = sorted(n for n in wanted_cmds if n in commands or n in cmd_alias)
core_names = sorted(set(cmd_alias.get(n, n) for n in names))
core_names = [n for n in core_names if n in commands]

# ---------------------------------------------------------------------- deep copy


def resolve(t):
    while t in aliases:
        t = aliases[t]
    return t


def needs_copy(t, seen=None):
    t = resolve(t)
    if t not in structs or t in unions:
        return False
    seen = seen or set()
    if t in seen:
        return False
    seen.add(t)
    for m in structs[t]:
        if m.ptr:
            return True
        # a structure held by value whose own pointers need copying (VkComputePipelineCreateInfo.stage)
        if not m.array and needs_copy(m.type, seen):
            return True
        if not m.array and m.selector and union_has_pointer_arm(m.type):
            return True
    return False


def union_has_pointer_arm(t):
    t = resolve(t)
    return t in unions and any(u.ptr and any(u.selection) for u in structs.get(t, []))


def union_arm_copy(u, src, dst):
    """The copy of a union's pointer member u (VkIndirectCommandsTokenDataEXT.pPushConstant)."""
    ut = resolve(u.type)
    if u.ptr != 1 or u.array:
        return None
    if ut == 'char':
        return f'{dst} = dc_str(a, {src});'
    if ut in unions or ut == 'void':
        return None
    if ut in structs and needs_copy(ut):
        return f'{dst} = dc_{ut}(a, {src}, 1);'
    if ut in structs or ut in handles or re.match(r'^(u?int\d+_t|float|double|size_t|Vk\w+)$', ut):
        return f'{dst} = dc_bytes(a, {src}, sizeof({ut}));'
    return None


def len_expr(m, prefix):
    if not m.len:
        return None
    l = m.len[0]
    if l in ('null-terminated',):
        return None
    if l.startswith('latexmath'):
        return None
    expr = re.sub(r'\b([a-zA-Z_][a-zA-Z0-9_]*)\b', lambda x: x.group(1) if x.group(1) in ('sizeof',) or x.group(1).isupper() else prefix + x.group(1), l)
    expr = expr.replace(prefix + prefix, prefix).replace('->' + prefix, '->')
    return expr


def member_copy(m, src, dst, prefix):
    """C statements that replace the pointer member m in dst with a deep copy of src's."""
    t = resolve(m.type)
    if not m.ptr:
        if not m.array and t in structs and t not in unions and needs_copy(t):
            return [f'dcin_{t}(a, &{dst}->{m.name}, &{src}->{m.name});']
        if not m.array and t in unions and m.selector:
            # the union member in use (geometry.triangles and its pNext chain, or what token.data.pPushConstant
            # points to), chosen by its selector
            cases = []
            for u in structs[t]:
                ut = resolve(u.type)
                if u.ptr:
                    copy = union_arm_copy(u, f'{src}->{m.name}.{u.name}', f'{dst}->{m.name}.{u.name}')
                elif u.array or ut not in structs or ut in unions or not needs_copy(ut):
                    copy = None
                else:
                    copy = f'dcin_{ut}(a, &{dst}->{m.name}.{u.name}, &{src}->{m.name}.{u.name});'
                if not copy:
                    continue
                for sel in u.selection:
                    if sel:
                        cases.append(f'  case {sel}: {copy} break;')
            if cases:
                return [f'switch ((int){src}->{m.selector}) {{'] + cases + ['  default: break;', '}']
        return []
    if m.name == 'pNext':
        return [f'{dst}->pNext = dc_chain(a, {src}->pNext);']
    n = len_expr(m, prefix)
    if t == 'char' and m.ptr == 1:
        return [f'{dst}->{m.name} = dc_str(a, {src}->{m.name});']
    if t == 'char' and m.ptr == 2:
        cnt = n or '0'
        return [f'{dst}->{m.name} = dc_strs(a, {src}->{m.name}, {cnt});']
    if m.ptr == 2:
        # an array of pointers to one structure each (ppGeometries): both levels are copied
        if n and len(m.len) > 1 and m.len[1] == '1' and t in structs and t not in unions:
            one = f'dc_{t}(a, {src}->{m.name}[k], 1)' if needs_copy(t) else f'dc_bytes(a, {src}->{m.name}[k], sizeof({t}))'
            return [f'if ({src}->{m.name}) {{',
                    f'  const {t} **pp = dc_alloc(a, sizeof(*pp) * (size_t)({n}));',
                    f'  for (size_t k = 0; pp && k < (size_t)({n}); k++) pp[k] = {src}->{m.name}[k] ? {one} : NULL;',
                    f'  {dst}->{m.name} = pp;',
                    '}']
        return []
    if t == 'void':
        if n:
            return [f'{dst}->{m.name} = dc_bytes(a, {src}->{m.name}, (size_t)({n}));']
        return []  # opaque pointer (user data, platform objects)
    if t in platform_types or (t not in structs and t not in handles and not re.match(r'^(u?int\d+_t|float|double|size_t|Vk\w+|VkBool32)$', t)):
        return []
    cnt = n or '1'
    if t in structs and t not in unions and needs_copy(t):
        return [f'{dst}->{m.name} = dc_{t}(a, {src}->{m.name}, (size_t)({cnt}));']
    ctype = t
    return [f'{dst}->{m.name} = dc_bytes(a, {src}->{m.name}, sizeof({ctype}) * (size_t)({cnt}));']


struct_order = []


def visit(t, seen):
    t = resolve(t)
    if t in seen or t not in structs or t in unions or not needs_copy(t):
        return
    seen.add(t)
    for m in structs[t]:
        if (m.ptr and m.name != 'pNext') or (not m.ptr and not m.array):
            visit(m.type, seen)
    struct_order.append(t)


# Only the structures this API selection can reach: those its features and extensions bring in, and
# what their members and the commands' parameters refer to.
allowed = set()
stack = [t for t in wanted_types if resolve(t) in structs]
for n in names:
    c = commands.get(cmd_alias.get(n, n))
    if c:
        stack += [p.type for p in c.params if resolve(p.type) in structs]
while stack:
    t = resolve(stack.pop())
    if t in allowed or t not in structs:
        continue
    allowed.add(t)
    stack += [m.type for m in structs[t] if resolve(m.type) in structs]
for t in list(structs):
    if t not in allowed:
        del structs[t]
        stype_of.pop(t, None)

seen = set()
for t in sorted(structs):
    visit(t, seen)

out_h, out_c = [], []
out_h.append('// Generated by gen.py from vk.xml. Do not edit.')
out_h.append('#pragma once')
out_h.append('#define VK_USE_PLATFORM_WAYLAND_KHR 1')
out_h.append('#define VK_USE_PLATFORM_XCB_KHR 1')
out_h.append('#define VK_USE_PLATFORM_XLIB_KHR 1')
out_h.append('#define VK_USE_PLATFORM_XLIB_XRANDR_EXT 1')
out_h.append('#include <vulkan/vulkan.h>')
out_h.append('#include "vkshim.h"')
out_c.append('// Generated by gen.py from vk.xml. Do not edit.')
out_c.append('#include "vkshim_gen.h"')
out_c.append('#include <string.h>')

# structs that exist in this header version only (guarded by their extension macros through vulkan.h)
present = set()
for t in struct_order:
    present.add(t)

for t in struct_order:
    out_c.append(f'static void *dc_{t}(struct dc *a, const {t} *s, size_t n);')
    out_c.append(f'static void dcin_{t}(struct dc *a, {t} *d, const {t} *s);')
for t in struct_order:
    # dcin_: the copy of one structure already copied byte for byte (an array element, or a structure held
    # by value inside another) gets copies of what its pointers point to
    out_c.append(f'static void dcin_{t}(struct dc *a, {t} *d, const {t} *s) {{')
    out_c.append('  (void)a; (void)d; (void)s;')
    for m in structs[t]:
        for b in member_copy(m, 's', 'd', 's->'):
            out_c.append('  ' + b)
    out_c.append('}')
    out_c.append(f'static void *dc_{t}(struct dc *a, const {t} *s, size_t n) {{')
    out_c.append('  if (!s || !n) return NULL;')
    out_c.append(f'  {t} *d = dc_alloc(a, sizeof({t}) * n);')
    out_c.append('  if (!d) return NULL;')
    out_c.append(f'  memcpy(d, s, sizeof({t}) * n);')
    out_c.append(f'  for (size_t i = 0; i < n; i++) dcin_{t}(a, &d[i], &s[i]);')
    out_c.append('  return d;')
    out_c.append('}')

# A struct's copier copies its own pNext through here, so this copies only the first known struct and
# lets that copier continue down the chain; walking the chain here as well would copy every tail again.
out_c.append('const void *dc_chain(struct dc *a, const void *p) {')
out_c.append('  for (const VkBaseInStructure *in = p; in; in = in->pNext) {')
out_c.append('    VkBaseOutStructure *n;')
out_c.append('    switch ((int)in->sType) {')
for t in sorted(stype_of):
    if resolve(t) != t or t in ('VkBaseInStructure', 'VkBaseOutStructure'):
        continue
    if t in present:
        out_c.append(f'    case {stype_of[t]}: return dc_{t}(a, (const {t} *)in, 1);')
    else:
        out_c.append(f'    case {stype_of[t]}: n = dc_bytes(a, in, sizeof({t})); if (n) n->pNext = (void *)dc_chain(a, in->pNext); return n;')
out_c.append('    default: dc_unknown(in->sType); break;')
out_c.append('    }')
out_c.append('  }')
out_c.append('  return NULL;')
out_c.append('}')

# ---------------------------------------------------------------------- commands


def first_type(c):
    return c.params[0].type if c.params else None


def level(c):
    t = first_type(c)
    if t in ('VkInstance', 'VkPhysicalDevice'):
        return 'instance'
    if t in ('VkDevice', 'VkQueue', 'VkCommandBuffer'):
        return 'device'
    return 'global'


def created(c):
    """The parameter receiving new handles, if this command creates objects."""
    if not c.params:
        return None
    p = c.params[-1]
    if p.ptr == 1 and not p.const and resolve(p.type) in handles:
        return p
    return None


def kind(c):
    n = c.name
    types = [p.type for p in c.params]
    if n.startswith('vkCmd'):
        return 'CMD'
    if created(c) and (n.startswith('vkCreate') or n.startswith('vkAllocate') or 'VkAllocationCallbacks' in types):
        return 'CREATE'
    if n.startswith('vkDestroy') or n in ('vkFreeMemory', 'vkFreeCommandBuffers', 'vkFreeDescriptorSets'):
        return 'DESTROY'
    if n in STATEFUL:
        return 'STATE'
    return 'PASS'


STATEFUL = {
    'vkBindBufferMemory', 'vkBindImageMemory', 'vkBindBufferMemory2', 'vkBindImageMemory2',
    'vkUpdateDescriptorSets', 'vkUpdateDescriptorSetWithTemplate', 'vkBeginCommandBuffer',
    'vkGetDeviceQueue', 'vkGetDeviceQueue2', 'vkEnumeratePhysicalDevices', 'vkGetSwapchainImagesKHR',
}

# Only replayable calls need to keep arguments beyond the return to the application.
AFTER = {
    'vkQueueSubmit': 'shim_submitted(submitCount, pSubmits, fence)',
    'vkQueueSubmit2': 'shim_submitted2(submitCount, pSubmits, fence)',
    'vkResetFences': 'shim_fences_reset(fenceCount, pFences)',
    'vkEndCommandBuffer': 'shim_cb_end(commandBuffer)',
    'vkResetCommandBuffer': 'shim_cb_reset(commandBuffer)',
    'vkResetCommandPool': 'shim_pool_reset(commandPool)',
    'vkMapMemory': 'shim_mapped(memory, *ppData, offset, size)',
    'vkMapMemory2': 'shim_mapped(pMemoryMapInfo->memory, *ppData, pMemoryMapInfo->offset, pMemoryMapInfo->size)',
    'vkUnmapMemory': 'shim_unmapped(memory)',
    'vkUnmapMemory2': 'shim_unmapped(pMemoryUnmapInfo->memory)',
    'vkGetMemoryFdKHR': 'shim_exported(pGetFdInfo->memory, pFd)',
}

AFTER_REQUIRES = {
    'vkMapMemory': 'ppData',
    'vkMapMemory2': 'pMemoryMapInfo && ppData',
    'vkUnmapMemory2': 'pMemoryUnmapInfo',
    'vkGetMemoryFdKHR': 'pGetFdInfo',
}

# Calls that hand out handles of objects the driver made in another call; they are logged like creates.
HANDS_OUT = {'vkEnumeratePhysicalDevices', 'vkGetDeviceQueue', 'vkGetDeviceQueue2', 'vkGetSwapchainImagesKHR'}

# Commands the runtime writes itself; the generated version is emitted as gen_<name> for it to call.
MANUAL = {
    'vkGetInstanceProcAddr', 'vkGetDeviceProcAddr', 'vkCreateInstance', 'vkCreateDevice', 'vkCreateDescriptorPool', 'vkDestroyDescriptorSetLayout',
    'vkEnumerateInstanceExtensionProperties', 'vkEnumerateInstanceLayerProperties', 'vkEnumerateInstanceVersion',
    'vkDestroyInstance', 'vkDestroyDevice',
    'vkWaitForFences', 'vkWaitSemaphores', 'vkQueueWaitIdle', 'vkDeviceWaitIdle', 'vkAllocateMemory',
}

# Commands whose arguments are deep-copied for replay.


def copies(c):
    return kind(c) in ('CMD', 'CREATE', 'STATE')


# Arrays of arrays whose inner lengths vk.xml does not give: each is as long as its build info's geometries.
INNER_LEN = {'ppBuildRangeInfos': 'pInfos[k].geometryCount', 'ppMaxPrimitiveCounts': 'pInfos[k].geometryCount'}


def arena(c):
    return 'commands->arena' if kind(c) == 'CMD' else '&r->base.dc'


def param_copy(c, p):
    """Expression giving the copy of parameter p (stored in the record)."""
    t = resolve(p.type)
    if not p.ptr:
        if p.array:
            # a fixed-size array parameter (blendConstants[4]) is the caller's storage
            size = re.search(r'\[\s*(\w+)\s*\]', p.decl).group(1)
            return f'dc_bytes({arena(c)}, {p.name}, sizeof({p.type}) * (size_t)({size}))'
        return f'{p.name}'
    if t == 'VkAllocationCallbacks':
        return 'NULL'
    if created(c) is p and (kind(c) == 'CREATE' or c.name in HANDS_OUT):
        return 'NULL'  # a replay writes into the record's own array (rec->out)
    n = len_expr(p, '')
    if n:
        # lengths referring to other parameters, possibly through a struct
        n = re.sub(r'\b([a-zA-Z_][a-zA-Z0-9_]*)\b', lambda x: x.group(1), n)
    if t == 'void':
        return f'dc_bytes({arena(c)}, {p.name}, (size_t)({n}))' if n else p.name
    if t == 'char':
        return f'dc_str({arena(c)}, {p.name})'
    if not p.const:
        return f'{p.name}'
    if p.ptr == 2 and p.name in INNER_LEN and n:
        inner = INNER_LEN[p.name]
        if t in structs and t not in unions and needs_copy(t):
            one = f'dc_{t}({arena(c)}, {p.name}[k], (size_t)({inner}))'
        else:
            one = f'dc_bytes({arena(c)}, {p.name}[k], sizeof({p.type}) * (size_t)({inner}))'
        return (f'({{ {p.type} **pp = {p.name} ? dc_alloc({arena(c)}, sizeof(*pp) * (size_t)({n})) : NULL; '
                f'for (size_t k = 0; pp && k < (size_t)({n}); k++) pp[k] = {one}; pp; }})')
    cnt = n or '1'
    if t in structs and t not in unions and needs_copy(t):
        return f'dc_{t}({arena(c)}, {p.name}, (size_t)({cnt}))'
    return f'dc_bytes({arena(c)}, {p.name}, sizeof({p.type}) * (size_t)({cnt}))'


def out_copy(c, p):
    """After the call: a copy of what an output parameter received. A replay writes into it; the
    application's own variable may be gone, or hold something else, by then."""
    t = resolve(p.type)
    if not p.ptr or p.const or t in ('VkAllocationCallbacks', 'char'):
        return None
    if created(c) is p and (kind(c) == 'CREATE' or c.name in HANDS_OUT):
        return None
    if t == 'void' and p.ptr < 2:
        return None
    n = len_expr(p, '') or '1'
    ptrs = {q.name for q in c.params if q.ptr}
    if n in ptrs:
        n = f'*{n}'
    elif not re.fullmatch(r'[A-Za-z0-9_]+', n):
        n = '1'
    return f'{p.name} ? dc_bytes({arena(c)}, {p.name}, sizeof(*{p.name}) * (size_t)({n})) : NULL'


def proto(c, prefix):
    args = ', '.join(p.decl for p in c.params) or 'void'
    return f'VKAPI_ATTR {c.ret} VKAPI_CALL {prefix}{c.name}({args})'


ids = {n: i for i, n in enumerate(core_names)}
out_h.append(f'#define SHIM_CMD_COUNT {len(core_names)}')
out_h.append('enum shim_cmd {')
for n in core_names:
    out_h.append(f'  SHIM_{n},')
out_h.append('};')
out_h.append('struct shim_down {')
for n in core_names:
    out_h.append(f'  PFN_{n} {n};')
out_h.append('};')
out_h.append('extern struct shim_down down;')
out_h.append('extern const char *const shim_cmd_names[SHIM_CMD_COUNT];')
out_h.append('extern const unsigned char shim_cmd_kind[SHIM_CMD_COUNT];')
out_h.append('enum { SHIM_PASS, SHIM_CMD, SHIM_CREATE, SHIM_DESTROY, SHIM_STATE };')
out_h.append('PFN_vkVoidFunction shim_lookup(const char *name);')
out_h.append('void shim_fill_down(PFN_vkVoidFunction (*get)(const char *name));')
out_h.append('void shim_replay(struct shim_rec *r);')
out_h.append('void shim_replay_command(struct shim_command *r);')
out_h.append('void shim_rec_free(struct shim_rec *r);')

for n in core_names:
    c = commands[n]
    if copies(c):
        out_h.append(f'struct rec_{n} {{')
        base = 'shim_command' if kind(c) == 'CMD' else 'shim_rec'
        out_h.append(f'  struct {base} base;')
        for p in c.params:
            decl = re.sub(r'\bconst\b', '', p.decl).replace('  ', ' ').strip()
            if '[' in decl:
                decl = re.sub(r'(\w+)\s*\[(.*)\]', r'*\1', decl)
                decl = decl.replace(p.name, p.name)
            out_h.append(f'  {decl};')
        out_h.append('};')

out_c.append('struct shim_down down;')
out_c.append('const char *const shim_cmd_names[SHIM_CMD_COUNT] = {')
for n in core_names:
    out_c.append(f'  "{n}",')
out_c.append('};')
kinds = {'PASS': 0, 'CMD': 1, 'CREATE': 2, 'DESTROY': 3, 'STATE': 4}
out_c.append('const unsigned char shim_cmd_kind[SHIM_CMD_COUNT] = {')
for n in core_names:
    out_c.append(f'  {kinds[kind(commands[n])]},')
out_c.append('};')
# the object type each creating command makes
out_h.append('extern const VkObjectType shim_cmd_objtype[SHIM_CMD_COUNT];')
out_h.append('int shim_destroy_object(VkObjectType type, uint64_t owner, uint64_t handle);')
out_c.append('const VkObjectType shim_cmd_objtype[SHIM_CMD_COUNT] = {')
for n in core_names:
    c = commands[n]
    cp = created(c) if kind(c) == 'CREATE' or n in ('vkEnumeratePhysicalDevices', 'vkGetDeviceQueue', 'vkGetDeviceQueue2', 'vkGetSwapchainImagesKHR') else None
    ot = objtype.get(resolve(cp.type)) if cp else None
    out_c.append(f'  {ot or "VK_OBJECT_TYPE_UNKNOWN"},')
out_c.append('};')
# destroying one object of a type, as the checkpoint tears the driver down
out_c.append('int shim_destroy_object(VkObjectType type, uint64_t owner, uint64_t handle) {')
out_c.append('  switch (type) {')
done_types = set()
for n in core_names:
    c = commands[n]
    if not (n.startswith('vkDestroy') or n == 'vkFreeMemory') or len(c.params) != 3:
        continue
    if c.params[2].type != 'VkAllocationCallbacks':
        continue
    ht = resolve(c.params[1].type)
    ot = objtype.get(ht)
    if not ot or ot in done_types:
        continue
    done_types.add(ot)
    ownt = c.params[0].type
    out_c.append(f'  case {ot}: if (!down.{n}) return 0; down.{n}(({ownt})(uintptr_t)owner, ({ht})(uintptr_t)handle, shim_allocator()); return 1;')
out_c.append('  default: return 0;')
out_c.append('  }')
out_c.append('}')

for n in core_names:
    c = commands[n]
    k = kind(c)
    if n in ('vkResetDescriptorPool', 'vkAcquireNextImageKHR', 'vkAcquireNextImage2KHR', 'vkQueuePresentKHR'):
        out_h.append(proto(c, 'shim_') + ';')
        continue
    out_c.append(proto(c, 'shim_') + ' {')
    alloc_params = [p for p in c.params if p.type == 'VkAllocationCallbacks']
    call_args = []
    for p in c.params:
        call_args.append('shim_allocator()' if p.type == 'VkAllocationCallbacks' else p.name)
    first = c.params[0].name if c.params else 'NULL'
    first_t = first_type(c)
    owner = f'(uint64_t)(uintptr_t){first}' if c.params and resolve(first_t) in handles else '0'
    if n in MANUAL:
        out_c[-1] = proto(c, 'gen_') + ' {'
        out_h.append(proto(c, 'gen_') + ';')
        out_h.append(proto(c, 'shim_') + ';')
    out_c.append(f'  shim_enter_cmd(SHIM_{n});')
    call = f'down.{n}({", ".join(call_args)})'
    invoke = call if c.ret == 'void' else f'{c.ret} res = {call}'
    res = 'res' if c.ret == 'VkResult' else 'VK_SUCCESS'
    if n == 'vkBeginCommandBuffer':
        out_c.append(f'  {invoke};')
        out_c.append(f'  if (!shim_begin_needs_record({owner}, pBeginInfo, res)) {{')
        out_c.append('    shim_leave();')
        out_c.append('    return res;')
        out_c.append('  }')
    if copies(c):
        if k == 'CMD':
            out_c.append('  struct shim_commands *commands;')
            out_c.append('  struct shim_command *record;')
            out_c.append(f'  if (shim_transient_cached({owner}) ||')
            out_c.append(f'      !shim_cmd_new(SHIM_{n}, sizeof(struct rec_{n}), {owner}, &commands, &record)) {{')
            out_c.append(f'    {invoke};')
            out_c.append('    shim_leave();')
            out_c.append('    return;' if c.ret == 'void' else '    return res;')
            out_c.append('  }')
            out_c.append(f'  struct rec_{n} *r = (struct rec_{n} *)record;')
        else:
            out_c.append(f'  struct rec_{n} *r = shim_rec_new(SHIM_{n}, sizeof(*r), {owner});')
        out_c.append('  if (r) {')
        for p in c.params:
            out_c.append(f'    r->{p.name} = {param_copy(c, p)};')
        out_c.append('  }')
    if k == 'CREATE' or n in HANDS_OUT:
        out_c.append('  shim_create_begin(r ? &r->base : NULL);')
    down_at = len(out_c)
    if n != 'vkBeginCommandBuffer':
        out_c.append(f'  {invoke};')
    if n in AFTER:
        checks = ['res == VK_SUCCESS'] if c.ret == 'VkResult' else []
        if n in AFTER_REQUIRES:
            checks.append(AFTER_REQUIRES[n])
        guard = f'if ({" && ".join(checks)}) ' if checks else ''
        out_c.append(f'  {guard}{AFTER[n]};')
    if copies(c):
        for p in c.params:
            oc = out_copy(c, p)
            if oc:
                out_c.append(f'  if (r) r->{p.name} = {oc};')
    if k == 'CREATE' or n in HANDS_OUT:
        cp = created(c)
        cnt = len_expr(cp, '') if cp.len else '1'
        if cp.len and not cp.len[0].startswith(('p', 'create', 'pAllocate')):
            cnt = cp.len[0]
        if n in ('vkEnumeratePhysicalDevices', 'vkGetSwapchainImagesKHR'):
            cnt = f'({cp.name} && {c.params[-2].name}) ? *{c.params[-2].name} : 0'
        out_c.append(f'  shim_created(r ? &r->base : NULL, {res}, (const uint64_t *)(const void *){cp.name}, sizeof(*{cp.name}), (size_t)({cnt}));')
    elif k == 'DESTROY':
        # The records let go before the driver does: once it has, another thread's create may be given the
        # same address, and its new record would be taken for the one that died.
        # the handle(s) being destroyed: second parameter, or an array with a count
        hp = [p for p in c.params[1:] if resolve(p.type) in handles]
        if hp:
            h = hp[-1]
            if h.ptr:
                cnt = len_expr(h, '') or '1'
                out_c.insert(down_at, f'  shim_destroyed({owner}, (const uint64_t *)(const void *){h.name}, sizeof(*{h.name}), (size_t)({cnt}));')
            else:
                out_c.insert(down_at, f'  {{ uint64_t h = (uint64_t)(uintptr_t){h.name}; shim_destroyed({owner}, &h, sizeof(h), 1); }}')
        elif c.params and resolve(first_t) in handles:
            out_c.insert(down_at, f'  {{ uint64_t h = (uint64_t)(uintptr_t){first}; shim_destroyed(0, &h, sizeof(h), 1); }}')
    elif k == 'CMD':
        out_c.append(f'  shim_cmd_recorded(commands, record, {res});')
    elif k == 'STATE':
        if n == 'vkBeginCommandBuffer':
            out_c.append('  if (!r || r->base.dc.failed) shim_cb_reset(commandBuffer);')
        out_c.append(f'  shim_recorded(r ? &r->base : NULL, {res});')
    if n in HANDS_OUT:
        out_c[-1] = out_c[-1]  # recorded through shim_created above
    out_c.append('  shim_leave();')
    if c.ret != 'void':
        out_c.append('  return res;')
    out_c.append('}')

# replay: call the driver with a record's copied arguments
for func, record, command in [('shim_replay', 'shim_rec', False), ('shim_replay_command', 'shim_command', True)]:
    out_c.append(f'void {func}(struct {record} *rec) {{')
    out_c.append('  switch (rec->cmd) {')
    for n in core_names:
        c = commands[n]
        if not copies(c) or (kind(c) == 'CMD') != command:
            continue
        out_c.append(f'  case SHIM_{n}: {{')
        out_c.append(f'    struct rec_{n} *r = (struct rec_{n} *)rec;')
        cp = created(c) if (kind(c) == 'CREATE' or n in HANDS_OUT) else None

        def replay_arg(p):
            if p.type == 'VkAllocationCallbacks':
                return 'shim_allocator()'
            if p is cp:
                return f'({p.type} *)rec->out'
            return f'r->{p.name}'

        result = 'rec->replay_result = ' if c.ret == 'VkResult' else ''
        out_c.append(f'    {result}down.{n}(' + ', '.join(replay_arg(p) for p in c.params) + ');')
        out_c.append('    break;')
        out_c.append('  }')
    out_c.append('  default: break;')
    out_c.append('  }')
    out_c.append('}')

# ---------------------------------------------------------------- the objects a recorded command names

# Members and parameters the driver ignores in some calls: they may hold anything then.
READ_IF = {
    ('VkRenderingAttachmentInfo', 'resolveImageView'): 's->resolveMode != VK_RESOLVE_MODE_NONE',
    ('VkAccelerationStructureBuildGeometryInfoKHR', 'srcAccelerationStructure'):
        's->mode == VK_BUILD_ACCELERATION_STRUCTURE_MODE_UPDATE_KHR',
    ('vkCmdBuildAccelerationStructureNV', 'src'): 'r->update',
}
# A push descriptor write: its set is ignored, and its type says which of its arrays is read.
PUSH_WRITE = '''static int gone_VkWriteDescriptorSet(const VkWriteDescriptorSet *s, shim_gone_fn gone, void *ctx) {
  for (uint32_t i = 0; i < s->descriptorCount; i++) {
    uint64_t h = 0;
    switch (s->descriptorType) {
    case VK_DESCRIPTOR_TYPE_SAMPLER:
      if (s->pImageInfo) h = (uint64_t)(uintptr_t)s->pImageInfo[i].sampler;
      break;
    case VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER:
    case VK_DESCRIPTOR_TYPE_SAMPLED_IMAGE:
    case VK_DESCRIPTOR_TYPE_STORAGE_IMAGE:
    case VK_DESCRIPTOR_TYPE_INPUT_ATTACHMENT:
      if (s->pImageInfo) h = (uint64_t)(uintptr_t)s->pImageInfo[i].imageView;
      break;
    case VK_DESCRIPTOR_TYPE_UNIFORM_TEXEL_BUFFER:
    case VK_DESCRIPTOR_TYPE_STORAGE_TEXEL_BUFFER:
      if (s->pTexelBufferView) h = (uint64_t)(uintptr_t)s->pTexelBufferView[i];
      break;
    case VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER:
    case VK_DESCRIPTOR_TYPE_STORAGE_BUFFER:
    case VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER_DYNAMIC:
    case VK_DESCRIPTOR_TYPE_STORAGE_BUFFER_DYNAMIC:
      if (s->pBufferInfo) h = (uint64_t)(uintptr_t)s->pBufferInfo[i].buffer;
      break;
    default:
      break;
    }
    if (h && gone(ctx, h)) return 1;
  }
  return gone_chain(s->pNext, gone, ctx);
}'''

held = {}  # whether a structure can name an object: itself, through a member or through its pNext chain


def can_name(t):
    t = resolve(t)
    if t not in structs or t in unions or t not in allowed:
        return False
    if t not in held:
        held[t] = False
        held[t] = any(m.name == 'pNext' or resolve(m.type) in handles or can_name(m.type) for m in structs[t])
    return held[t]


def gone_member(t, m, at):
    """Statements that return 1 when the structure member m of s names a gone object."""
    mt = resolve(m.type)
    if m.name == 'pNext':
        return ['if (gone_chain(s->pNext, gone, ctx)) return 1;']
    if mt not in handles and not can_name(mt):
        return []
    if m.ptr:
        if m.ptr != 1 or not member_copy(m, 's', 'd', 's->'):
            return []
        cnt = len_expr(m, 's->') or '1'
        see = (f'{at}[k] && gone(ctx, (uint64_t)(uintptr_t){at}[k])' if mt in handles
               else f'gone_{mt}(&{at}[k], gone, ctx)')
        return [f'for (size_t k = 0; {at} && k < (size_t)({cnt}); k++)', f'  if ({see}) return 1;']
    if m.array:
        if '][' in m.decl:
            return []
        size = re.search(r'\[\s*(\w+)\s*\]', m.decl).group(1)
        see = f'{at}[k] && gone(ctx, (uint64_t)(uintptr_t){at}[k])' if mt in handles else f'gone_{mt}(&{at}[k], gone, ctx)'
        return [f'for (size_t k = 0; k < (size_t)({size}); k++)', f'  if ({see}) return 1;']
    if mt in handles:
        return [f'if ({at} && gone(ctx, (uint64_t)(uintptr_t){at})) return 1;']
    return [f'if (gone_{mt}(&{at}, gone, ctx)) return 1;']


namers = sorted(t for t in structs if can_name(t))
out_c.append('static int gone_chain(const void *chain, shim_gone_fn gone, void *ctx);')
for t in namers:
    out_c.append(f'static int gone_{t}(const {t} *s, shim_gone_fn gone, void *ctx);')
for t in namers:
    if t == 'VkWriteDescriptorSet':
        out_c.append(PUSH_WRITE)
        continue
    out_c.append(f'static int gone_{t}(const {t} *s, shim_gone_fn gone, void *ctx) {{')
    out_c.append('  (void)s; (void)gone; (void)ctx;')
    for m in structs[t]:
        lines = gone_member(t, m, f's->{m.name}')
        cond = READ_IF.get((t, m.name))
        if lines and cond:
            lines = [f'if ({cond}) {{'] + lines + ['}']
        out_c.extend('  ' + x for x in lines)
    out_c.append('  return 0;')
    out_c.append('}')
out_c.append('static int gone_chain(const void *chain, shim_gone_fn gone, void *ctx) {')
out_c.append('  for (const VkBaseInStructure *p = chain; p; p = p->pNext) {')
out_c.append('    switch ((int)p->sType) {')
done_stypes = set()
for t in namers:
    stype = stype_of.get(t)
    # a chained structure that only has its own chain is passed by the loop
    if not stype or stype in done_stypes or not any(
            m.name != 'pNext' and (resolve(m.type) in handles or can_name(m.type)) for m in structs[t]):
        continue
    done_stypes.add(stype)
    out_c.append(f'    case {stype}: if (gone_{t}((const {t} *)p, gone, ctx)) return 1; break;')
out_c.append('    default: break;')
out_c.append('    }')
out_c.append('  }')
out_c.append('  return 0;')
out_c.append('}')

out_h.append('// Whether a recorded command names an object for which gone() says so.')
out_h.append('typedef int (*shim_gone_fn)(void *ctx, uint64_t handle);')
out_h.append('int shim_command_gone(const struct shim_command *rec, shim_gone_fn gone, void *ctx);')
out_c.append('int shim_command_gone(const struct shim_command *rec, shim_gone_fn gone, void *ctx) {')
out_c.append('  switch (rec->cmd) {')
for n in core_names:
    c = commands[n]
    if kind(c) != 'CMD':
        continue
    lines = []
    # the first parameter is the command buffer itself
    for p in c.params[1:]:
        t = resolve(p.type)
        if t not in handles and not can_name(t):
            continue
        at = f'r->{p.name}'
        see = (lambda x: f'{x} && gone(ctx, (uint64_t)(uintptr_t){x})') if t in handles else None
        if not p.ptr:
            if p.array:
                continue
            one = [f'if ({see(at)}) return 1;' if see else f'if (gone_{t}(&{at}, gone, ctx)) return 1;']
        else:
            if p.ptr != 1 or not p.const:
                continue
            cnt = len_expr(p, 'r->') or '1'
            one = [f'for (size_t k = 0; {at} && k < (size_t)({cnt}); k++)',
                   f'  if ({see(at + "[k]") if see else f"gone_{t}(&{at}[k], gone, ctx)"}) return 1;']
        cond = READ_IF.get((n, p.name))
        lines += [f'if ({cond}) {{'] + one + ['}'] if cond else one
    if lines:
        out_c.append(f'  case SHIM_{n}: {{')
        out_c.append(f'    const struct rec_{n} *r = (const struct rec_{n} *)rec;')
        out_c.extend('    ' + x for x in lines)
        out_c.append('    break;')
        out_c.append('  }')
out_c.append('  default: break;')
out_c.append('  }')
out_c.append('  return 0;')
out_c.append('}')

# name lookup: every command and alias the registry wants, to our forwarder
out_c.append('struct shim_name { const char *name; PFN_vkVoidFunction fn; };')
out_c.append('static const struct shim_name shim_names[] = {')
for n in names:
    core = cmd_alias.get(n, n)
    if core in commands:
        out_c.append(f'  {{"{n}", (PFN_vkVoidFunction)shim_{core}}},')
out_c.append('};')
out_c.append('PFN_vkVoidFunction shim_lookup(const char *name) {')
out_c.append('  for (size_t i = 0; i < sizeof(shim_names) / sizeof(shim_names[0]); i++)')
out_c.append('    if (!strcmp(shim_names[i].name, name)) return shim_names[i].fn;')
out_c.append('  return NULL;')
out_c.append('}')
# Only what is still missing: a later instance adds the entry points of the extensions it enables, and a
# pointer the driver gave once stays the same.
out_c.append('void shim_fill_down(PFN_vkVoidFunction (*get)(const char *name)) {')
for n in core_names:
    alts = [n] + [a for a, b in cmd_alias.items() if b == n]
    out_c.append(f'  if (!down.{n}) down.{n} = (PFN_{n})get("{n}");')
    for a in alts[1:]:
        out_c.append(f'  if (!down.{n}) down.{n} = (PFN_{n})get("{a}");')
out_c.append('}')

open(os.path.join(HERE, 'vkshim_gen.h'), 'w', newline='\n').write('\n'.join(out_h) + '\n')
open(os.path.join(HERE, 'vkshim_gen.c'), 'w', newline='\n').write('\n'.join(out_c) + '\n')
print(f'{len(core_names)} commands, {len(struct_order)} deep-copied structs, {len(stype_of)} chain types')
