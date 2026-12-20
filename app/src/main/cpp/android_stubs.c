#include <stddef.h>
#include <string.h>
#include <unistd.h>
#include <setjmp.h>
#include "picoc.h"

/* Missing POSIX/BSD symbols on Android Bionic API 24 */
size_t confstr(int name, char *buf, size_t len) {
    (void)name;
    if (buf && len > 0) buf[0] = '\0';
    return 0;
}
char *ctermid(char *s) {
    static char term[] = "/dev/tty";
    if (s) { strcpy(s, term); return s; }
    return term;
}
int getdtablesize(void) { return 1024; }
long gethostid(void) { return 0; }
int getlogin_r(char *buf, size_t bufsize) {
    if (buf && bufsize > 0) buf[0] = '\0';
    return -1;
}
char *getpass(const char *prompt) { (void)prompt; return ""; }
useconds_t ualarm(useconds_t usecs, useconds_t interval) {
    (void)usecs; (void)interval; return 0;
}
char *index(const char *s, int c) { return strchr(s, c); }
char *rindex(const char *s, int c) { return strrchr(s, c); }

/* PicoC platform hooks for Android */
void PlatformInit(Picoc *pc) { (void)pc; }
void PlatformLibraryInit(Picoc *pc) { (void)pc; }
void PlatformCleanup(Picoc *pc) { (void)pc; }
char *PlatformGetLine(char *Buf, int MaxLen, const char *Prompt) {
    (void)Buf; (void)MaxLen; (void)Prompt; return NULL;
}
void PicocPlatformScanFile(Picoc *pc, const char *FileName) {
    (void)pc; (void)FileName;
}
void PlatformExit(Picoc *pc, int RetVal) {
    pc->PicocExitValue = RetVal;
    longjmp(pc->PicocExitBuf, 1);
}
void PicocInitialise(Picoc *pc, int StackSize) {
    PicocInitialize(pc, StackSize);
}
