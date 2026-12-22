/* stand-in for android.hardware.graphics.mapper@3.0.so on a tree older than Android 11: only the one symbol
   composer@2.1-resources.so imports. IMapper::getService returns sp<IMapper> through a hidden pointer (r0): store null. */
void _ZN7android8hardware8graphics6mapper4V3_07IMapper10getServiceERKNSt3__112basic_stringIcNS5_11char_traitsIcEENS5_9allocatorIcEEEEb(void **ret, const void *name, int get_stub)
{ (void)name; (void)get_stub; *ret = 0; }
