#include "common.h"
enum { PUSH, ADD, SUB, MUL, DUP, SWAP, JNZ, JMP, DEC, POP, HALT, XOR, SHL, AND, OR, NOP2 };
static u32 run(const int *code) { u32 st[64]; int sp = 0, pc = 0; u32 steps = 0;
    for (;;) { steps++; switch (code[pc++]) {
        case PUSH: st[sp++] = (u32)code[pc++]; break; case ADD: sp--; st[sp-1] += st[sp]; break; case SUB: sp--; st[sp-1] -= st[sp]; break;
        case MUL: sp--; st[sp-1] *= st[sp]; break; case DUP: st[sp] = st[sp-1]; sp++; break; case SWAP: { u32 t = st[sp-1]; st[sp-1] = st[sp-2]; st[sp-2] = t; } break;
        case JNZ: { int t = code[pc++]; if (st[sp-1]) pc = t; } break; case JMP: pc = code[pc]; break; case DEC: st[sp-1]--; break; case POP: sp--; break;
        case XOR: sp--; st[sp-1] ^= st[sp]; break; case SHL: sp--; st[sp-1] <<= (st[sp] & 31); break; case AND: sp--; st[sp-1] &= st[sp]; break; case OR: sp--; st[sp-1] |= st[sp]; break;
        case HALT: return st[0] ^ steps; default: return 0xdead; } } }
static void bf(const char *prog) { static u8 tape[30000]; int p = 0, pc = 0, n = 0; while (prog[n]) n++;
    while (pc < n) { switch (prog[pc]) { case '>': p++; break; case '<': p--; break; case '+': tape[p]++; break; case '-': tape[p]--; break; case '.': sys3(4, 1, (int)&tape[p], 1); break;
        case '[': if (!tape[p]) { int d = 1; while (d) { pc++; if (prog[pc] == '[') d++; else if (prog[pc] == ']') d--; } } break;
        case ']': if (tape[p]) { int d = 1; while (d) { pc--; if (prog[pc] == ']') d++; else if (prog[pc] == '[') d--; } } break; } pc++; } }
static const char *names[] = {"zero", "one", "two", "three", "four", "five", "six", "seven"};
static int classify(int v) { switch (v) { case 0: return 10; case 1: return 21; case 2: return 33; case 3: return 47; case 4: return 52; case 5: return 68; case 6: return 71; case 7: return 89; case 8: return 90; case 9: return 101; case 10: return 111; default: return -1; } }
int cmain(void) {
    int prog[] = { PUSH, 0, PUSH, 5000, SWAP, PUSH, 3, MUL, PUSH, 7, XOR, PUSH, 1, ADD, SWAP, DEC, JNZ, 4, POP, HALT };
    int prog2[] = { PUSH, 1, PUSH, 300, SWAP, PUSH, 3, MUL, PUSH, 1, ADD, SWAP, DEC, JNZ, 4, POP, HALT };
    wr("vm1 "); putx(run(prog)); wr("vm2 "); putx(run(prog2));
    bf("++++++++[>++++[>++>+++>+++>+<<<<-]>+>+>->>+[<]<-]>>.>---.+++++++..+++.>>.<-.<.+++.------.--------.>>+.>++."); 
    u32 acc = 0; for (int i = -2; i < 14; i++) acc = acc * 5 + (u32)classify(i); wr("sw "); putx(acc);
    for (int i = 0; i < 8; i++) { wr(names[i]); wr(" "); } nl();
    return 0;
}
