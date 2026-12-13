package android.util;

import java.util.ArrayList;
import java.util.List;
import java.util.TreeMap;

/** JVM unit tests only: a TreeMap-backed SparseArray for media3's extractors (see TextUtils). */
public class SparseArray<E> implements Cloneable {
    private final TreeMap<Integer, E> map = new TreeMap<>();

    public SparseArray() {}

    public SparseArray(int initialCapacity) {}

    private List<Integer> keys() {
        return new ArrayList<>(map.keySet());
    }

    public int size() { return map.size(); }
    public E get(int key) { return map.get(key); }
    public E get(int key, E valueIfKeyNotFound) { E v = map.get(key); return v == null ? valueIfKeyNotFound : v; }
    public void put(int key, E value) { map.put(key, value); }
    public void append(int key, E value) { map.put(key, value); }
    public void delete(int key) { map.remove(key); }
    public void remove(int key) { map.remove(key); }
    public void removeAt(int index) { map.remove(keys().get(index)); }
    public void clear() { map.clear(); }
    public int keyAt(int index) { return keys().get(index); }
    public E valueAt(int index) { return map.get(keys().get(index)); }
    public void setValueAt(int index, E value) { map.put(keys().get(index), value); }
    public int indexOfKey(int key) { return keys().indexOf(key); }
    public boolean contains(int key) { return map.containsKey(key); }

    public int indexOfValue(E value) {
        int i = 0;
        for (E v : map.values()) {
            if (v == value) return i;
            i++;
        }
        return -1;
    }
}
