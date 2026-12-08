package com.github.regularrabbit05.trollcord;

import net.dv8tion.jda.api.JDA;
import net.dv8tion.jda.api.JDABuilder;
import net.dv8tion.jda.api.OnlineStatus;
import net.dv8tion.jda.api.entities.*;
import net.dv8tion.jda.api.entities.channel.concrete.VoiceChannel;
import net.dv8tion.jda.api.entities.channel.unions.AudioChannelUnion;
import net.dv8tion.jda.api.events.guild.voice.GuildVoiceUpdateEvent;
import net.dv8tion.jda.api.events.message.MessageReceivedEvent;
import net.dv8tion.jda.api.hooks.ListenerAdapter;
import net.dv8tion.jda.api.hooks.VoiceDispatchInterceptor;
import net.dv8tion.jda.api.requests.GatewayIntent;
import net.dv8tion.jda.api.utils.cache.CacheFlag;
import org.jetbrains.annotations.NotNull;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.util.Comparator;
import java.util.Map;
import java.util.Optional;
import java.util.Random;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

public class Bot extends ListenerAdapter implements Runnable {
    public static void main(String[] args) throws InterruptedException, IOException {
        final String token = System.getenv("BOT_TOKEN");
        final String id = System.getenv("BOT_SOUNDBOARD_ID");
        final String activity = System.getenv("BOT_ACTIVITY") == null ? "" : System.getenv("BOT_ACTIVITY");
        final String chance = System.getenv("BOT_CHANCE") == null ? "100" : System.getenv("BOT_CHANCE");
        final String trigger = System.getenv("BOT_TRIGGER") == null || System.getenv("BOT_TRIGGER").isBlank()
                ? null : System.getenv("BOT_TRIGGER");

        if (token == null || id == null || token.isBlank() || id.isBlank() || chance.isBlank()) {
            System.err.println("ENV: Bot token or bot soundboard id is empty");
            return;
        }

        int chanceInt;
        try {
            chanceInt = Integer.parseInt(chance);
            if (chanceInt <= 0) throw new NumberFormatException();
        } catch (Exception ignored) {
            System.err.println("Env: Bot change has been specified but is not an integer");
            return;
        }

        final Bot bot = new Bot(token, id, activity, chanceInt, trigger);

        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            LoggerFactory.getLogger(Bot.class).info("Shutting down...");
            bot.stop();
        }));

        bot.awaitShutdown();
    }

    private final JDA jda;
    private final ScheduledExecutorService scheduler;
    private final int chance;
    private final String trigger, soundboardId;
    private final Random random;
    private final Map<Long, Long> pending = new ConcurrentHashMap<>();

    public Bot(String token, String soundboardId, String activity, int chance, String trigger) throws IOException {
        this.trigger = trigger;
        this.soundboardId = soundboardId;
        this.chance = chance;
        this.random = new Random();
        this.jda = JDABuilder.createDefault(token).enableCache(CacheFlag.VOICE_STATE)
                .enableIntents(GatewayIntent.GUILD_EXPRESSIONS, GatewayIntent.GUILD_VOICE_STATES, GatewayIntent.GUILD_MESSAGES, GatewayIntent.MESSAGE_CONTENT).addEventListeners(this)
                .disableCache(CacheFlag.MEMBER_OVERRIDES)
                .enableCache(CacheFlag.SOUNDBOARD_SOUNDS)
                .setVoiceDispatchInterceptor(new NoVoiceConnection())
                .setActivity(Activity.customStatus(activity))
                .setStatus(OnlineStatus.ONLINE)
                .build();
        this.scheduler = Executors.newScheduledThreadPool(1);
        this.scheduler.scheduleAtFixedRate(this, 15, 60, TimeUnit.SECONDS);
    }

    public void stop() {
        jda.shutdown();
        scheduler.shutdown();
    }

    @SuppressWarnings("ResultOfMethodCallIgnored")
    public void awaitShutdown() throws InterruptedException {
        jda.awaitShutdown();
        scheduler.awaitTermination(1, TimeUnit.MINUTES);
    }

    @Override
    public void run() {
        if (random.nextInt(chance) != 0) return;
        this.jda.getGuilds().parallelStream()
                .forEach(g -> getPopulatedVoiceChannel(g).ifPresent(this::doForChannel));
    }

    @Override
    public void onMessageReceived(@NotNull MessageReceivedEvent event) {
        if (!event.isFromGuild() || event.isWebhookMessage() || event.getAuthor().isSystem() || event.getAuthor().isBot()) return;
        if (event.getMessage().getContentStripped().equalsIgnoreCase(trigger)) {
            if (event.getMember() == null || event.getMember().getVoiceState() == null
                    || event.getMember().getVoiceState().getChannel() == null) {
                getPopulatedVoiceChannel(event.getGuild()).ifPresent(this::doForChannel);
            } else {
                doForChannel(event.getMember().getVoiceState().getChannel().asVoiceChannel());
            }
        }
    }

    @Override
    public void onGuildVoiceUpdate(@NotNull GuildVoiceUpdateEvent event) {
        if (!event.getMember().equals(event.getGuild().getSelfMember())) return;
        final AudioChannelUnion joined = event.getChannelJoined();
        if (joined == null || !pending.remove(event.getGuild().getIdLong(), joined.getIdLong())) return;
        play(joined.asVoiceChannel());
    }

    private Optional<VoiceChannel> getPopulatedVoiceChannel(final Guild g) {
        return g.getVoiceChannels().stream()
                .filter(vc -> !vc.getMembers().isEmpty())
                .max(Comparator.comparingInt(vc -> vc.getMembers().size()));
    }

    private void doForChannel(final VoiceChannel vc) {
        if (vc == null) return;
        final SoundboardSound sbd = vc.getGuild().getSoundboardSoundById(soundboardId);
        if (sbd == null || !sbd.isAvailable()) return;
        if (isSelfIn(vc)) {
            play(vc);
            return;
        }
        pending.put(vc.getGuild().getIdLong(), vc.getIdLong());
        jda.getDirectAudioController().connect(vc);
    }

    private void play(final VoiceChannel vc) {
        scheduler.schedule(() -> {
            if (isSelfIn(vc)) jda.getDirectAudioController().disconnect(vc.getGuild());
        }, 5, TimeUnit.SECONDS);
        final SoundboardSound sbd = vc.getGuild().getSoundboardSoundById(soundboardId);
        if (sbd != null && sbd.isAvailable()) sbd.sendTo(vc).queue();
    }

    private boolean isSelfIn(final VoiceChannel vc) {
        final GuildVoiceState state = vc.getGuild().getSelfMember().getVoiceState();
        return state != null && state.getChannel() != null && state.getChannel().getIdLong() == vc.getIdLong();
    }

    private static final class NoVoiceConnection implements VoiceDispatchInterceptor {
        @Override
        public void onVoiceServerUpdate(@NotNull VoiceServerUpdate update) { }

        @Override
        public boolean onVoiceStateUpdate(@NotNull VoiceStateUpdate update) {
            return true;
        }
    }
}
