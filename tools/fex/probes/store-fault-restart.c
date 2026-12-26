#include <windows.h>
#include <stdio.h>
#include <string.h>

struct registers {
  DWORD eax, ecx, esp, flags;
};

struct instruction {
  const char *name;
  int size;
  unsigned char bytes[5];
  int popped;
  int destination;
  int stack_in_target;
};

static const struct instruction instructions[] = {
  {"mov [ebx], eax", 2, {0x89, 0x03}, 0, 0, 0},
  {"push eax", 1, {0x50}, 0, 0, 0},
  {"pop dword [ebx]", 2, {0x8f, 0x03}, 4, 0, 0},
  {"pop word [ebx]", 3, {0x66, 0x8f, 0x03}, 2, 0, 0},
  {"pop dword [esp]", 3, {0x8f, 0x04, 0x24}, 4, 4, 1},
  {"pop word [esp]", 4, {0x66, 0x8f, 0x04, 0x24}, 2, 2, 1},
  {"pop dword [esp + 8]", 4, {0x8f, 0x44, 0x24, 0x08}, 4, 12, 1},
  {"pop word [esp + 8]", 5, {0x66, 0x8f, 0x44, 0x24, 0x08}, 2, 10, 1},
  {"adc [ebx], eax", 2, {0x11, 0x03}, 0, 0, 0},
  {"sbb [ebx], eax", 2, {0x19, 0x03}, 0, 0, 0},
  {"rcl dword [ebx], 1", 2, {0xd1, 0x13}, 0, 0, 0},
  {"rcr dword [ebx], 1", 2, {0xd1, 0x1b}, 0, 0, 0},
  {"rcl dword [ebx], 3", 3, {0xc1, 0x13, 0x03}, 0, 0, 0},
  {"rcr dword [ebx], 3", 3, {0xc1, 0x1b, 0x03}, 0, 0, 0},
  {"rcl dword [ebx], cl", 2, {0xd3, 0x13}, 0, 0, 0},
  {"rcr dword [ebx], cl", 2, {0xd3, 0x1b}, 0, 0, 0},
};

static struct registers result;
static DWORD host_stack;
static unsigned char *out;

static void emit(const void *bytes, size_t size) {
  memcpy(out, bytes, size);
  out += size;
}

static void emit_address(const char *opcode, size_t size, const void *address) {
  DWORD value = (DWORD)(ULONG_PTR)address;
  emit(opcode, size);
  emit(&value, sizeof(value));
}

static void fill(unsigned char *memory) {
  for (int i = 0; i < 16; i++) {
    memory[i] = 0x81 + i * 3;
  }
}

static void run(const struct instruction *test, int carry, int target_in_code, struct registers *registers, unsigned char *memory) {
  unsigned char *code = VirtualAlloc(NULL, 0x4000, MEM_COMMIT | MEM_RESERVE, PAGE_EXECUTE_READWRITE);
  unsigned char *target = code + (target_in_code ? 0x800 : 0x2800);
  fill(target);
  out = code;
  emit("\x60", 1);
  emit_address("\x89\x25", 2, &host_stack);
  if (test->stack_in_target) {
    emit_address("\xbc", 1, target);
  } else {
    emit("\x68\x11\x11\x11\x11\x68\x22\x22\x22\x22\x68\x33\x33\x33\x33", 15);
  }
  emit_address("\xbb", 1, target);
  emit("\xb8\xef\xbe\xad\xde\xb9\x03\x00\x00\x00\x38\xc0", 12);
  emit(carry ? "\xf9" : "\xf8", 1);
  emit(test->bytes, test->size);
  emit_address("\xa3", 1, &result.eax);
  emit_address("\x89\x0d", 2, &result.ecx);
  emit_address("\x89\x25", 2, &result.esp);
  emit_address("\x8b\x25", 2, &host_stack);
  emit("\x9c", 1);
  emit_address("\x8f\x05", 2, &result.flags);
  emit("\x61\xc3", 2);
  FlushInstructionCache(GetCurrentProcess(), code, 0x1000);
  ((void (*)(void))code)();
  *registers = result;
  registers->esp -= test->stack_in_target ? (DWORD)(ULONG_PTR)target : host_stack - 12;
  registers->flags &= 0xc5;
  memcpy(memory, target, 16);
  VirtualFree(code, 0, MEM_RELEASE);
}

static int popped_correctly(const struct instruction *test, const struct registers *registers, const unsigned char *memory) {
  unsigned char expected[16];
  if (!test->popped) {
    return 1;
  }
  fill(expected);
  if (test->stack_in_target) {
    memcpy(expected + test->destination, expected, test->popped);
  } else {
    memset(expected + test->destination, 0x33, test->popped);
  }
  return registers->esp == (DWORD)test->popped && !memcmp(memory, expected, sizeof(expected));
}

int main(void) {
  int failed = 0;
  for (int carry = 0; carry < 2; carry++) {
    for (size_t i = 0; i < sizeof(instructions) / sizeof(*instructions); i++) {
      int wrong = 0;
      for (int round = 0; round < 20; round++) {
        struct registers expected, actual;
        unsigned char expected_memory[16], actual_memory[16];
        run(&instructions[i], carry, 0, &expected, expected_memory);
        run(&instructions[i], carry, 1, &actual, actual_memory);
        wrong += memcmp(&expected, &actual, sizeof(actual)) || memcmp(expected_memory, actual_memory, sizeof(actual_memory)) ||
                 !popped_correctly(&instructions[i], &expected, expected_memory) ||
                 !popped_correctly(&instructions[i], &actual, actual_memory);
      }
      printf("%s carry=%d %s %d/20\n", wrong ? "FAIL" : "ok  ", carry, instructions[i].name, wrong);
      failed += wrong != 0;
    }
  }
  printf("failed %d\n", failed);
  return failed != 0;
}
