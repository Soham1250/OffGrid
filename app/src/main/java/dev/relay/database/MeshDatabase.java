package dev.relay.database;

import androidx.annotation.NonNull;
import androidx.room.Dao;
import androidx.room.Database;
import androidx.room.Entity;
import androidx.room.Insert;
import androidx.room.OnConflictStrategy;
import androidx.room.PrimaryKey;
import androidx.room.Query;
import androidx.room.RoomDatabase;

import java.util.List;

@Database(entities = {MeshDatabase.StoredPacket.class, MeshDatabase.Address.class}, version = 2,
    autoMigrations = {@androidx.room.AutoMigration(from = 1, to = 2)})
public abstract class MeshDatabase extends RoomDatabase {
    public abstract Rows rows();

    @Entity(tableName = "packets")
    public static class StoredPacket {
        @PrimaryKey @NonNull public String id = "";
        public long expires;
        @NonNull public byte[] envelope = new byte[0];
        @NonNull public byte[] forwarding = new byte[0];
        public boolean receipt;
        @androidx.annotation.Nullable public String localBody;
    }

    @Entity(tableName = "local_address")
    public static class Address {
        @PrimaryKey public int singleton = 1;
        public long address;
    }

    @Dao
    public interface Rows {
        @Query("DELETE FROM packets WHERE expires <= :now") void prune(long now);
        @Query("SELECT COUNT(*) FROM packets") int count();
        @Query("SELECT * FROM packets") List<StoredPacket> all();
        @Query("SELECT * FROM packets WHERE id = :id") StoredPacket get(String id);
        @Insert(onConflict = OnConflictStrategy.REPLACE) void put(StoredPacket packet);
        @Query("SELECT * FROM local_address WHERE singleton = 1") Address address();
        @Insert void insert(Address address);
    }
}
