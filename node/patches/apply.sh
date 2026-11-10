#!/bin/sh
# ---------------------------------------------------------------------------
# 为 Quectel M2 环境编译 RP2040 节点固件所需的补丁
#
# 用法：
#   bash node/patches/apply.sh <rp2040-lora 工程根目录>
#
# 处理两处（幂等，可重复执行）：
#   1) src/boards/rp2040/gpio-board.c   —— GCC 14 将不兼容回调视为错误
#   2) src/boards/rp2040/sx126x-board.c —— BUSY 等待增加超时
# ---------------------------------------------------------------------------
set -e

ROOT=${1:-.}
GB="$ROOT/src/boards/rp2040/gpio-board.c"
SB="$ROOT/src/boards/rp2040/sx126x-board.c"

[ -f "$GB" ] || { echo "找不到 $GB"; exit 1; }
[ -f "$SB" ] || { echo "找不到 $SB"; exit 1; }

echo "==> 补丁 1/2: gpio-board.c 回调类型"
python3 - "$GB" <<'PY'
import sys
p = sys.argv[1]
s = open(p).read()
if '(gpio_irq_callback_t)' in s:
    print('    已打过，跳过')
else:
    old = 'GPIO_IRQ_EDGE_RISE,true,irqHandler'
    new = 'GPIO_IRQ_EDGE_RISE,true,(gpio_irq_callback_t)irqHandler'
    if old not in s:
        print('    未找到目标语句，请手工检查')
        sys.exit(1)
    s = s.replace(old, new, 1)
    open(p, 'w').write(s)
    print('    完成')
PY

echo "==> 补丁 2/2: sx126x-board.c BUSY 超时"
python3 - "$SB" <<'PY'
import sys, re
p = sys.argv[1]
s = open(p).read()
if 'BUSY stuck' in s:
    print('    已打过，跳过')
else:
    pat = re.compile(r'void\s+SX126xWaitOnBusy\s*\(\s*void\s*\)\s*\{[^}]*\}', re.S)
    m = pat.search(s)
    if not m:
        print('    未找到 SX126xWaitOnBusy，请手工检查')
        sys.exit(1)
    new = '''void SX126xWaitOnBusy( void )
{
    /* 增加 500ms 超时：芯片无响应时不再无限等待 */
    uint32_t t0 = to_ms_since_boot( get_absolute_time() );
    while( GpioRead( &SX126x.BUSY ) == 1 )
    {
        if( ( to_ms_since_boot( get_absolute_time() ) - t0 ) > 500 )
        {
            printf( "[sx126x] BUSY stuck >500ms -- radio not responding\\n" );
            fflush( stdout );
            return;
        }
    }
}'''
    s = s[:m.start()] + new + s[m.end():]
    if '#include <stdio.h>' not in s:
        s = '#include <stdio.h>\n#include "pico/time.h"\n' + s
    open(p, 'w').write(s)
    print('    完成')
PY

echo "==> 全部补丁已应用"
