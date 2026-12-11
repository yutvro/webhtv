package com.fongmi.android.tv.db.dao;

import androidx.room.Dao;
import androidx.room.Query;

import com.fongmi.android.tv.bean.Download;

import java.util.List;

@Dao
public abstract class DownloadDao extends BaseDao<Download> {

    @Query("SELECT * FROM `Download` ORDER BY createTime DESC")
    public abstract List<Download> findAll();

    @Query("SELECT * FROM `Download` WHERE id = :id")
    public abstract Download find(String id);

    @Query("SELECT * FROM `Download` WHERE historyKey = :historyKey ORDER BY createTime DESC")
    public abstract List<Download> findByHistoryKey(String historyKey);

    @Query("SELECT * FROM `Download` WHERE historyKey = :historyKey AND status = 3 ORDER BY createTime DESC")
    public abstract List<Download> findDoneByHistoryKey(String historyKey);

    /** 按集链接单独查已完成记录：historyKey 含 cid，下载时与播放时 cid 不一致时兜底。 */
    @Query("SELECT * FROM `Download` WHERE episodeUrl = :episodeUrl AND status = 3 ORDER BY createTime DESC LIMIT 1")
    public abstract Download findDoneByEpisodeUrl(String episodeUrl);

    @Query("SELECT * FROM `Download` WHERE status IN (0, 1) ORDER BY createTime ASC")
    public abstract List<Download> findActive();

    @Query("DELETE FROM `Download` WHERE id = :id")
    public abstract void delete(String id);

    @Query("DELETE FROM `Download`")
    public abstract void deleteAll();
}
