import struct, sys
from capstone import *
fn, idx = sys.argv[1], int(sys.argv[2])
data = open(fn, 'rb').read(); n = struct.unpack_from('<I', data, 0)[0]
RS = 8 + 4*0
# Rec: isa u32, nbytes u32, code[64], ...
SIZE = 4 + 4 + 64 + 64 + 4 + 256 + 64 + 4 + 256 + 8 + 256 + 8 + 256 + 8
isa, nbytes = struct.unpack_from('<II', data, 4 + idx*SIZE)
code = data[4 + idx*SIZE + 8: 4 + idx*SIZE + 8 + nbytes]
md = Cs(CS_ARCH_ARM, CS_MODE_THUMB if isa else CS_MODE_ARM); md.skipdata = True
for i in md.disasm(code, 0x10000000): print("  %08x: %-8s %s" % (i.address, i.mnemonic, i.op_str))
