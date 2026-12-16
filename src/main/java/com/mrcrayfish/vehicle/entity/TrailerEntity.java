package com.mrcrayfish.vehicle.entity;

import com.mrcrayfish.vehicle.Config;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.syncher.EntityDataAccessor;
import net.minecraft.network.syncher.EntityDataSerializers;
import net.minecraft.network.syncher.SynchedEntityData;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.sounds.SoundSource;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.MoverType;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.Vec3;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.api.distmarker.OnlyIn;

import javax.annotation.Nullable;

/**
 * Author: MrCrayfish
 */
public abstract class TrailerEntity extends VehicleEntity
{
    public static final EntityDataAccessor<Integer> PULLING_ENTITY = SynchedEntityData.defineId(TrailerEntity.class, EntityDataSerializers.INT);

    // Monotonic per-side tick counters avoid client gameTime jumps from ClientboundSetTimePacket.
    private static long clientTickId;
    private static long serverTickId;

    private Entity pullingEntity;
    private int clientPendingPullingEntityId = -1;

    private long lastOwnTickId = Long.MIN_VALUE;
    private long savedOldTickId = Long.MIN_VALUE;
    private double savedOldX;
    private double savedOldY;
    private double savedOldZ;
    private float savedOldYRot;

    public float wheelRotation;
    public float prevWheelRotation;

    public static void onClientTickStart()
    {
        clientTickId++;
    }

    public static void onServerTickStart()
    {
        serverTickId++;
    }

    private static long getCurrentTick(Level level)
    {
        return level.isClientSide() ? clientTickId : serverTickId;
    }

    public TrailerEntity(EntityType<?> entityType, Level worldIn)
    {
        super(entityType, worldIn);
        this.setMaxUpStep(1.0F);
    }

    @Override
    protected void defineSynchedData()
    {
        super.defineSynchedData();
        this.entityData.define(PULLING_ENTITY, -1);
    }

    @Override
    public boolean isPickable()
    {
        return true;
    }

    @Override
    public void onSyncedDataUpdated(EntityDataAccessor<?> key) {
        super.onSyncedDataUpdated(key);

        if(this.level().isClientSide() && key.equals(PULLING_ENTITY))
        {
            int requestedPullingEntityId = this.entityData.get(PULLING_ENTITY);
            if(requestedPullingEntityId == -1)
            {
                this.clientPendingPullingEntityId = -1;
                this.resetPullingOrMaybeTrailer();
            }
            else
            {
                this.clientPendingPullingEntityId = requestedPullingEntityId;
            }
        }
    }

    @Override
    public void onUpdateVehicle()
    {
        long tickId = getCurrentTick(this.level());
        this.lastOwnTickId = tickId;
        if(this.savedOldTickId == tickId)
        {
            // Restore pre-move interpolation endpoints clobbered by setOldPosAndRot/baseTick when the puller ticked earlier this same tick.
            this.xo = this.xOld = this.savedOldX;
            this.yo = this.yOld = this.savedOldY;
            this.zo = this.zOld = this.savedOldZ;
            this.yRotO = this.savedOldYRot;
            this.savedOldTickId = Long.MIN_VALUE;
        }

        if(this.level().isClientSide())
        {
            if(this.pullingEntity != null && this.pullingEntity.isRemoved())
            {
                this.pullingEntity = null;
                this.savedOldTickId = Long.MIN_VALUE;
                int syncedPullingId = this.entityData.get(PULLING_ENTITY);
                if(syncedPullingId != -1)
                {
                    this.clientPendingPullingEntityId = syncedPullingId;
                }
            }
            if(this.clientPendingPullingEntityId != -1)
            {
                Entity potentialPullingEntity = this.level().getEntity(this.clientPendingPullingEntityId);
                if(potentialPullingEntity instanceof Player || (potentialPullingEntity instanceof VehicleEntity && ((VehicleEntity) potentialPullingEntity).canTowTrailer()))
                {
                    this.clientPendingPullingEntityId = -1;
                    if(this.pullingEntity != potentialPullingEntity)
                    {
                        this.setPullingOrMaybeTrailer(potentialPullingEntity);
                    }
                }
            }
        }

        if(!this.level().isClientSide() && this.pullingEntity != null)
        {
            double threshold = Config.SERVER.trailerDetachThreshold.get() + Math.abs(this.getHitchOffset() / 16.0) * this.getProperties().getBodyPosition().getScale();
            if(this.pullingEntity.distanceTo(this) > threshold)
            {
                this.level().playSound(null, this.pullingEntity.blockPosition(), SoundEvents.ITEM_BREAK, SoundSource.PLAYERS, 1.0F, 1.0F);
                this.resetPullingOrMaybeTrailer();
            }
        }

        if(!this.level().isClientSide() && this.pullingEntity != null && (!this.pullingEntity.isAlive() || (this.pullingEntity instanceof VehicleEntity && ((VehicleEntity) this.pullingEntity).getTrailer() != null && !((VehicleEntity) this.pullingEntity).getTrailer().equals(this))))
        {
            this.resetPullingOrMaybeTrailer();
        }

        if(this.pullingEntity instanceof VehicleEntity)
        {
            return;
        }

        this.prevWheelRotation = this.wheelRotation;

        Vec3 motion = this.getDeltaMovement();
        this.setDeltaMovement(motion.x(), motion.y() - 0.08, motion.z());

        if(this.pullingEntity != null)
        {
            this.updatePullingMotion();
        }
        else
        {
            motion = this.getDeltaMovement();
            this.setDeltaMovement(motion.x() * 0.75, motion.y(), motion.z() * 0.75);
            this.move(MoverType.SELF, this.getDeltaMovement());
        }

        this.checkInsideBlocks();

        float speed = (float) (Math.sqrt(Math.pow(this.getX() - this.xo, 2) + Math.pow(this.getY() - this.yo, 2) + Math.pow(this.getZ() - this.zo, 2)) * 20);
        wheelRotation -= 90F * (speed / 10F);
    }

    public void updateFromPuller()
    {
        if(this.pullingEntity == null)
        {
            return;
        }

        long tickId = getCurrentTick(this.level());
        boolean trailerAlreadyTicked = this.lastOwnTickId == tickId;

        double prevX = this.getX();
        double prevY = this.getY();
        double prevZ = this.getZ();

        if(!trailerAlreadyTicked)
        {
            this.savedOldX = prevX;
            this.savedOldY = prevY;
            this.savedOldZ = prevZ;
            // Set interpolation origin immediately too in case this trailer's own tick is skipped on a chunk border.
            this.xo = this.xOld = prevX;
            this.yo = this.yOld = prevY;
            this.zo = this.zOld = prevZ;
            this.yRotO = this.getYRot();
        }

        this.prevWheelRotation = this.wheelRotation;

        Vec3 motion = this.getDeltaMovement();
        this.setDeltaMovement(motion.x(), motion.y() - 0.08, motion.z());
        this.updatePullingMotion();
        this.checkInsideBlocks();

        if(!trailerAlreadyTicked)
        {
            this.savedOldYRot = this.yRotO;
            this.savedOldTickId = tickId;
        }

        float speed = (float) (Math.sqrt(Math.pow(this.getX() - prevX, 2) + Math.pow(this.getY() - prevY, 2) + Math.pow(this.getZ() - prevZ, 2)) * 20);
        this.wheelRotation -= 90F * (speed / 10F);

        if(trailerAlreadyTicked)
        {
            // When this trailer ticked before its puller, tickPassenger already ran earlier this tick; sync mounted riders to the new pose.
            for(Entity passenger : this.getPassengers())
            {
                this.positionRider(passenger, Entity::setPos);
            }
        }

        if(this.trailer != null && this.trailer.isAlive())
        {
            this.trailer.updateFromPuller();
        }
    }

    private void updatePullingMotion()
    {
        Vec3 towBar = this.pullingEntity.position();
        if(this.pullingEntity instanceof VehicleEntity)
        {
            VehicleEntity vehicle = (VehicleEntity) this.pullingEntity;
            Vec3 towBarVec = vehicle.getProperties().getTowBarPosition();
            towBarVec = new Vec3(towBarVec.x * 0.0625, towBarVec.y * 0.0625, towBarVec.z * 0.0625 + vehicle.getProperties().getBodyPosition().getZ());
            if(vehicle instanceof LandVehicleEntity)
            {
                LandVehicleEntity landVehicle = (LandVehicleEntity) vehicle;
                towBar = towBar.add(towBarVec.yRot((float) Math.toRadians(-vehicle.getYRot() + landVehicle.additionalYaw)));
            }
            else
            {
                towBar = towBar.add(towBarVec.yRot((float) Math.toRadians(-vehicle.getYRot())));
            }
        }

        this.setYRot((float) Math.toDegrees(Math.atan2(towBar.z - this.getZ(), towBar.x - this.getX()) - Math.toRadians(90F)));
        double deltaRot = (double) (this.yRotO - this.getYRot());
        if (deltaRot < -180.0D)
        {
            this.yRotO += 360.0F;
        }
        else if (deltaRot >= 180.0D)
        {
            this.yRotO -= 360.0F;
        }

        Vec3 vec = new Vec3(0, 0, this.getHitchOffset() * 0.0625).yRot((float) Math.toRadians(-this.getYRot())).add(towBar);
        Vec3 motion = this.getDeltaMovement();
        this.setDeltaMovement(vec.x - this.getX(), motion.y(), vec.z - this.getZ());
        this.move(MoverType.SELF, this.getDeltaMovement());
    }

    @Override
    public double getPassengersRidingOffset()
    {
        return 0.0;
    }

    public void resetPullingOrMaybeTrailer()
    {
        if(this.pullingEntity instanceof VehicleEntity)
        {
            ((VehicleEntity) this.pullingEntity).setTrailerAndPulling(null);
        }
        else
        {
            this.setPulling(null);
        }
    }

    public void setPullingOrMaybeTrailer(Entity entity)
    {
        this.resetPullingOrMaybeTrailer();

        if(entity instanceof VehicleEntity)
        {
            ((VehicleEntity) entity).setTrailerAndPulling(this);
        }
        else
        {
            this.setPulling(entity);
        }
    }

    public void setPulling(@Nullable Entity pulling)
    {
        if(pulling instanceof Player || (pulling instanceof VehicleEntity && pulling.getVehicle() == null && ((VehicleEntity) pulling).canTowTrailer()))
        {
            if(!this.level().isClientSide())
            {
                this.entityData.set(PULLING_ENTITY, pulling.getId(), true);
            }
            this.pullingEntity = pulling;
            this.lerpSteps = 0;
        }
        else
        {
            if(!this.level().isClientSide())
            {
                this.entityData.set(PULLING_ENTITY, -1, true);
            }
            this.pullingEntity = null;
            this.savedOldTickId = Long.MIN_VALUE;
        }
    }

    @Nullable
    public Entity getPullingEntity()
    {
        return pullingEntity;
    }

    @Override
    @OnlyIn(Dist.CLIENT)
    public void lerpTo(double x, double y, double z, float yaw, float pitch, int posRotationIncrements, boolean teleport)
    {
        // Ignore RTT-lagged server snaps while pulled so client position tracks the puller directly;
        // ClientPacketListener still updates VecDeltaCodec before calling lerpTo so detaching stays in sync.
        if(this.pullingEntity != null)
        {
            this.lerpSteps = 0;
            return;
        }
        this.lerpX = x;
        this.lerpY = y;
        this.lerpZ = z;
        this.lerpYaw = (double) yaw;
        this.lerpPitch = (double) pitch;
        this.lerpSteps = 1;
    }

    @Override
    @OnlyIn(Dist.CLIENT)
    public void lerpMotion(double x, double y, double z)
    {
        if(this.pullingEntity != null)
        {
            return;
        }
        super.lerpMotion(x, y, z);
    }

    @Override
    public boolean canMountTrailer()
    {
        return false;
    }

    public abstract double getHitchOffset();

    @Override
    protected boolean canRide(Entity entityIn)
    {
        return false;
    }

    // TODO save player link

    @Override
    public boolean shouldBeSaved()
    {
        return (this.pullingEntity == null || this.pullingEntity instanceof Player) && super.shouldBeSaved();
    }

    @Override
    public boolean save(CompoundTag compound)
    {
        return (this.pullingEntity == null || this.pullingEntity instanceof Player) && super.save(compound);
    }
}
