package org.bakasu.bakasu.data.companion;

import java.io.*;
import java.nio.ByteBuffer;
import java.util.Base64;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.CRC32;

/** Framing only. BridgeChannel still handles the authenticated protocol. */
final class VmWire implements Closeable {
    interface Accept { void incoming(Port p, boolean spawn); }
    private final InputStream in;
    private final OutputStream out;
    private final Closeable owner;
    private final ConcurrentMap<Integer,Port> ports = new ConcurrentHashMap<>();
    private final AtomicInteger next;
    private final int parity;
    private volatile boolean live = true;
    private static final int MAIN=1, SPAWN=2, DATA=3, END=4, LIMIT=384;
    private static final byte[] EOF = new byte[0];

    VmWire(InputStream in, OutputStream out, Closeable owner, boolean watch) {
        this.in = new BufferedInputStream(in);
        this.out = out;
        this.owner = owner;
        parity = watch ? 1 : 0;
        next = new AtomicInteger((ThreadLocalRandom.current().nextInt() & ~1) | parity);
    }

    boolean alive() { return live; }

    void start(Accept accept) {
        Thread reader = new Thread(() -> {
            byte[] line = new byte[640];
            int used = 0;
            try {
                for (int b; live && (b=in.read()) >= 0;) {
                    if (b == '\n') {
                        if (used != 0 && used <= line.length) receive(line,used,accept);
                        used = 0;
                    } else if (used < line.length) line[used++] = (byte)b;
                    else used = line.length+1;
                }
            } catch (IOException ignored) {
                // The other endpoint exited.
            } finally { close(); }
        }, "LocalBridgeReader");
        reader.setDaemon(true);
        reader.start();
    }

    Port open(boolean spawn) throws IOException {
        if (!live || ports.size() >= 16) throw new IOException("Bridge unavailable");
        Port p = new Port(next.getAndAdd(2));
        if (ports.putIfAbsent(p.id,p)!=null) throw new IOException("Duplicate stream");
        try { send(spawn ? SPAWN : MAIN,p.id,EOF,0,0); }
        catch (IOException e) { p.finish(); throw e; }
        return p;
    }

    private synchronized void send(int kind,int id,byte[] buf,int off,int size) throws IOException {
        if (!live) throw new EOFException();
        ByteBuffer frame = ByteBuffer.allocate(9+size);
        frame.put((byte)kind).putInt(id).put(buf,off,size);
        CRC32 crc = new CRC32();
        crc.update(frame.array(),0,5+size);
        frame.putInt((int)crc.getValue());
        byte[] encoded = Base64.getEncoder().encode(frame.array());
        out.write(encoded);
        out.write('\n');
        out.flush();
    }

    private void receive(byte[] line,int n,Accept accept) throws IOException {
        byte[] raw;
        try { raw=Base64.getDecoder().decode(java.util.Arrays.copyOf(line,n)); }
        catch (IllegalArgumentException bad) { reset(); return; }
        if (raw.length<9 || raw.length>LIMIT+9) { reset(); return; }
        CRC32 crc=new CRC32();
        crc.update(raw,0,raw.length-4);
        ByteBuffer f=ByteBuffer.wrap(raw);
        if ((int)crc.getValue()!=f.getInt(raw.length-4)) { reset(); return; }
        int kind=f.get(), id=f.getInt();
        Port p=ports.get(id);
        if (kind==MAIN || kind==SPAWN) {
            if ((id&1)==parity || p!=null || ports.size()>=16 || raw.length!=9) {
                send(END,id,EOF,0,0);
                return;
            }
            p=new Port(id);
            ports.put(id,p);
            accept.incoming(p,kind==SPAWN);
        } else if (p!=null) {
            if (kind==END) p.finish();
            else if (kind!=DATA || raw.length==9 || p.queue.remainingCapacity()<2 ||
                     !p.queue.offer(java.util.Arrays.copyOfRange(raw,5,raw.length-4))) p.close();
        }
    }

    private void reset() { for (Port p:ports.values()) p.finish(); }
    @Override public void close() {
        live=false;
        reset();
        try { owner.close(); } catch (IOException ignored) {}
    }

    final class Port implements Closeable {
        final int id;
        final BlockingQueue<byte[]> queue=new ArrayBlockingQueue<>(512);
        volatile boolean ended;
        Port(int id) { this.id=id; }
        boolean connected() { return live && !ended; }
        final InputStream input=new InputStream() {
            byte[] part=EOF;
            int pos;
            @Override public int read() throws IOException {
                byte[] b=new byte[1];
                return read(b,0,1)<0 ? -1 : b[0]&255;
            }
            @Override public int read(byte[] b,int off,int len) throws IOException {
                if (len==0) return 0;
                if (pos==part.length) {
                    if (ended && queue.isEmpty()) return -1;
                    try { part=queue.take(); }
                    catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new InterruptedIOException(); }
                    pos=0;
                    if (part==EOF) return -1;
                }
                int count=Math.min(len,part.length-pos);
                System.arraycopy(part,pos,b,off,count);
                pos+=count;
                return count;
            }
            @Override public void close() { Port.this.close(); }
        };
        final OutputStream output=new OutputStream() {
            @Override public void write(int b) throws IOException { write(new byte[]{(byte)b},0,1); }
            @Override public void write(byte[] b,int off,int len) throws IOException {
                while (len>0) {
                    if (!connected()) throw new EOFException();
                    int count=Math.min(LIMIT,len);
                    send(DATA,id,b,off,count);
                    off+=count;
                    len-=count;
                }
            }
            @Override public void close() { Port.this.close(); }
        };
        private boolean finish() {
            if (!ports.remove(id,this)) return false;
            ended=true;
            queue.offer(EOF);
            return true;
        }
        @Override public void close() {
            if (finish() && live) {
                try { send(END,id,EOF,0,0); } catch (IOException ignored) {}
            }
        }
    }
}
