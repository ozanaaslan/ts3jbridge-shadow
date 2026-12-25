package com.github.ozanaaslan.ts3jbridge.shadow.server;

import java.util.List;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;

/** The tables of the database. */
interface Tables {

    interface Servers extends JpaRepository<State.Server, Integer> {}

    interface Channels extends JpaRepository<State.Channel, Integer> {}

    interface Groups extends JpaRepository<State.Group, Integer> {}

    interface Members extends JpaRepository<State.Member, String> {}

    interface Bans extends JpaRepository<State.Ban, Integer> {}

    interface Avatars extends JpaRepository<State.Avatar, String> {}

    interface Keys extends JpaRepository<State.Key, String> {}

    interface Posts extends JpaRepository<State.Post, Long> {
        List<State.Post> findByChannelAndIdLessThanOrderByIdDesc(int channel, long before, Pageable page);

        @Query("select max(p.id) from ShadowPost p")
        Long newest();

        @Modifying
        @Transactional
        @Query("delete from ShadowPost p where p.channel = :channel")
        void clear(@Param("channel") int channel);
    }

    interface Sounds extends JpaRepository<State.Sound, String> {
        /** Without the sounds themselves: ID, name, member, duration, time. */
        @Query("select s.id, s.name, s.member, s.milliseconds, s.time from ShadowSound s order by s.time")
        List<Object[]> known();

        @Modifying
        @Transactional
        @Query("update ShadowSound s set s.name = :name where s.id = :id")
        void rename(@Param("id") String id, @Param("name") String name);

        @Modifying
        @Transactional
        @Query("delete from ShadowSound s where s.id = :id")
        void remove(@Param("id") String id);
    }

    interface Mails extends JpaRepository<State.Mail, Integer> {}

    interface Expectations extends JpaRepository<State.Expected, String> {}

    interface Rules extends JpaRepository<State.Rule, Integer> {}

    interface Metrics extends JpaRepository<State.Metric, Long> {
        List<State.Metric> findByTimeGreaterThanEqualOrderByTime(long time);
    }

    interface Entries extends JpaRepository<State.Entry, Long> {
        /** The latest first; empty texts fit everything. */
        @Query("select e from ShadowEntry e where (:kind = '' or e.kind = :kind) and (:who = '' or e.actor = :who or e.target = :who)"
                + " and (:open = false or e.pending = true) order by e.id desc")
        List<State.Entry> find(@Param("kind") String kind, @Param("who") String who, @Param("open") boolean open, Pageable page);

        long countByKindAndTarget(String kind, String target);

        long countByPendingTrue();

        @Modifying
        @Transactional
        @Query("delete from ShadowEntry e where e.time < :before and e.kind not in ('report', 'warning')")
        void sweep(@Param("before") long before);
    }
}
