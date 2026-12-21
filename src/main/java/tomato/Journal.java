package tomato;

import java.io.*;
import java.nio.*;
import java.nio.channels.*;
import java.nio.file.*;
import java.util.*;
import java.util.function.Consumer;
import java.util.zip.CRC32;
import static java.nio.charset.StandardCharsets.UTF_8;

/** Length + CRC framed transaction log. Force before applying each transaction.
 * A torn final frame is truncated on recovery. One process holds an exclusive lock. */
final class Journal implements AutoCloseable {
    static final int LIMIT=16*1024*1024;
    final FileChannel file;
    final FileLock lock;
    Journal(Path path, Consumer<List<?>> replay) throws IOException {
        Path parent=path.toAbsolutePath().getParent();Files.createDirectories(parent);
        file=FileChannel.open(path,StandardOpenOption.CREATE,StandardOpenOption.READ,StandardOpenOption.WRITE);
        lock=file.tryLock();if(lock==null)throw new IOException("Database is already locked");
        long valid=0;long size=file.size();
        while(valid<size){
            file.position(valid);
            ByteBuffer h=ByteBuffer.allocate(8);if(!read(h)){file.truncate(valid);break;}h.flip();
            int n=h.getInt(),expected=h.getInt();
            if(n<=0||n>LIMIT)throw new IOException("Invalid journal frame at "+valid);
            if(size-valid-8<n){file.truncate(valid);break;}
            ByteBuffer p=ByteBuffer.allocate(n);if(!read(p)){file.truncate(valid);break;}
            byte[] bytes=p.array();CRC32 crc=new CRC32();crc.update(bytes);
            if((int)crc.getValue()!=expected){if(valid+8+n==size){file.truncate(valid);break;}throw new IOException("Journal checksum failure at "+valid);}
            replay.accept(Json.list(Json.parse(new String(bytes,UTF_8))));valid+=8+n;
        }
        file.position(file.size());
    }
    private boolean read(ByteBuffer b)throws IOException{while(b.hasRemaining()){if(file.read(b)<0)return false;}return true;}
    void append(List<?> tx)throws IOException{
        byte[] bytes=Json.stringify(tx).getBytes(UTF_8);if(bytes.length>LIMIT)throw new IOException("Journal transaction too large");
        CRC32 crc=new CRC32();crc.update(bytes);ByteBuffer b=ByteBuffer.allocate(8+bytes.length).putInt(bytes.length).putInt((int)crc.getValue()).put(bytes);b.flip();
        long before=file.size();file.position(before);
        try{while(b.hasRemaining())file.write(b);file.force(false);}
        catch(IOException e){try{file.truncate(before);file.force(false);}catch(IOException ignored){}throw e;}
    }
    public void close()throws IOException{lock.release();file.close();}
}
